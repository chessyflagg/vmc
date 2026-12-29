package io.wasteland.progression.later;

import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.later.LaterChapterEngine.DefenseOutcome;
import io.wasteland.progression.later.LaterChapterEngine.LaterResult;
import io.wasteland.progression.later.LaterChapterModels.LaterGoal;
import io.wasteland.progression.later.LaterEvidence.EliteContributionAuthority;
import io.wasteland.progression.later.LaterEvidence.EliteContributionReceipt;
import io.wasteland.progression.later.LaterEvidence.EliteMobEvidence;
import io.wasteland.progression.later.LaterOpenGate.OpenProof;
import io.wasteland.progression.season.CanonicalKV;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.SeasonDefensePolicy;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonLedger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * One representative pure policy + shared ledger test for P3-102:
 * - real frozen C13/C16 defense receipts and C11/C15/C16 elite effective-damage receipts;
 * - multi-participant shared target=1 weights (no top-killer single-player fallback);
 * - zero-damage joined participant gets no weight, non-QA bystander is rejected;
 * - cross-chapter / cross-target event UUID replay is refused;
 * - cold-read reopen preserves weights and rejects tampered mixed/cross-prefix/overweight state.
 *
 * It does NOT repeat per-chapter native suites and runs only the representative shared path.
 * Usage: LaterSharedCombatLedgerTest <packetsDir> <reference/full-season-candidate.json> <tmpDir>
 */
public final class LaterSharedCombatLedgerTest {
    private static final UUID QA1 = LaterChaptersDataDrivenTest.QA1;
    private static final UUID QA2 = LaterChaptersDataDrivenTest.QA2;
    private static final UUID OUTSIDER = UUID.fromString("99999999-9999-4999-8999-999999999999");
    private static final String WORLD = LaterChaptersDataDrivenTest.WORLD;
    private static final String LEASE = "io.wasteland.progression.api.RegionSpawnBudget";

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            throw new IllegalArgumentException(
                    "usage: LaterSharedCombatLedgerTest <packetsDir> <reference/full-season-candidate.json> <tmpDir>");
        }
        Path packets = Path.of(args[0]);
        Path fullSeason = Path.of(args[1]);
        Path tmp = Path.of(args[2]);
        Files.createDirectories(tmp);

        policyChecks();
        scenarioC13SharedDefenseAndColdRead(tmp.resolve("c13"), packets, fullSeason);
        scenarioZeroParticipantAndBystander(tmp.resolve("zero"), packets, fullSeason);
        scenarioMixedNormalSharedPrevention(tmp.resolve("mixed"), packets, fullSeason);
        scenarioEliteSharedAndC16Sequencing(tmp.resolve("elite-c16"), packets, fullSeason);
        System.out.println("LATER_SHARED_COMBAT_LEDGER_TEST_PASS checks=" + checks);
    }

    // ------------------------------------------------------------------ pure policy checks

    private static void policyChecks() {
        // Explicit allowlists only: no arbitrary target/site/chapter.
        check(LaterCombatPolicy.defenseTarget(13, "c13_grid_crisis_drill") != null
                        && "candidate_w1_west_hub".equals(LaterCombatPolicy.defenseTarget(13, "c13_grid_crisis_drill").siteRef()),
                "C13 defense target allowlisted on frozen hub");
        check(LaterCombatPolicy.defenseTarget(16, "c16_dawn_defense_phase") != null
                        && "TBD_FIELD_SURVEY_C16_DAWN_MONUMENT".equals(
                        LaterCombatPolicy.defenseTarget(16, "c16_dawn_defense_phase").siteRef()),
                "C16 defense target allowlisted on frozen dawn monument");
        check(LaterCombatPolicy.defenseTarget(13, "c4_defense_hold") == null
                        && LaterCombatPolicy.defenseTarget(12, "c13_grid_crisis_drill") == null
                        && LaterCombatPolicy.defenseTarget(13, "c16_dawn_defense_phase") == null,
                "arbitrary/cross-chapter defense targets rejected");
        check(LaterCombatPolicy.eliteTarget(11, "c11_frost_elite_encounter") != null
                        && LaterCombatPolicy.eliteTarget(15, "c15_joint_elite_operation") != null
                        && LaterCombatPolicy.eliteTarget(16, "c16_dawn_boss_phase") != null,
                "C11/C15/C16 elite targets allowlisted");
        check("c16_dawn_defense_phase".equals(LaterCombatPolicy.C16_ELITE.requiresCompletedGoalId()),
                "C16 boss requires completed C16 defense lease phase");
        check(LaterCombatPolicy.eliteTarget(11, "c11_opt_frost_sample_kill") == null
                        && LaterCombatPolicy.eliteTarget(14, "c15_joint_elite_operation") == null,
                "non-elite/arbitrary goals cannot use shared elite path");
        check(SeasonDefensePolicy.AUTHORIZED_DEFENSE_GOAL_IDS.equals(Set.of("c4_defense_hold")),
                "C4-only AUTHORIZED_DEFENSE_GOAL_IDS unchanged (C8/C13/C16 use explicit factories)");

        List<String> prefixes = LaterCombatPolicy.allSharedEventKeyPrefixes();
        check(prefixes.size() == 7 && Set.copyOf(prefixes).size() == 7,
                "7 explicit shared combat event namespaces (C4/C8/C13/C16 defense + C11/C15/C16 elite)");
        UUID event = new UUID(0L, 424242L);
        List<String> keys = LaterCombatPolicy.allSharedEventDedupKeys(event);
        check(keys.size() == 7 && Set.copyOf(keys).size() == 7, "same UUID produces 7 distinct target keys");
        for (String key : keys) {
            check(key.matches("[A-Za-z0-9_.:-]{1,128}"), "shared event key matches ledger EventCredit regex: " + key);
        }
        check(LaterCombatPolicy.C13_DEFENSE.eventDedupKey(event).equals("c13:defense:c13_grid_crisis_drill:" + event),
                "C13 event namespace");
        check(LaterCombatPolicy.C16_DEFENSE.eventDedupKey(event).equals("c16:defense:c16_dawn_defense_phase:" + event),
                "C16 defense event namespace");
        check(LaterCombatPolicy.C16_ELITE.eventDedupKey(event).equals("c16:elite:c16_dawn_boss_phase:" + event),
                "C16 elite event namespace");
        SeasonDefenseReceipt c13 = defenseReceipt(event, "c13_grid_crisis_drill", "candidate_w1_west_hub",
                WORLD, "lease-policy", Set.of(QA1), 4, 0, 2, 2);
        SeasonDefenseReceipt c16 = defenseReceipt(event, "c16_dawn_defense_phase",
                "TBD_FIELD_SURVEY_C16_DAWN_MONUMENT", WORLD, "lease-policy", Set.of(QA1), 4, 0, 2, 2);
        check(c13.eventDedupKey().equals(LaterCombatPolicy.C13_DEFENSE.eventDedupKey(event))
                        && c16.eventDedupKey().equals(LaterCombatPolicy.C16_DEFENSE.eventDedupKey(event)),
                "SeasonDefenseReceipt keeps independent C13/C16 dedup namespaces");

        check(LaterCombatPolicy.effectiveDamageUnits(0.0) == 0
                        && LaterCombatPolicy.effectiveDamageUnits(-3.0) == 0
                        && LaterCombatPolicy.effectiveDamageUnits(1.26) == 13
                        && LaterCombatPolicy.effectiveDamageUnits(0.001) == 1,
                "effective damage -> deterministic fixed-point units (positive real hit never zero)");

        List<EliteMobEvidence> mobs = List.of(
                new EliteMobEvidence(new UUID(0L, 11L), "FROST", true),
                new EliteMobEvidence(new UUID(0L, 12L), "MINER", true));
        EliteContributionReceipt valid = new EliteContributionReceipt(event, "c11_frost_elite_encounter",
                LaterCombatPolicy.C11_ELITE.siteRef(), WORLD, LEASE, "lease-policy",
                "wastelandprogression:event_mob", mobs, Set.of(QA1, QA2),
                Map.of(QA1, 30, QA2, 10), 1_000L, 2_000L);
        check(LaterCombatPolicy.validEliteReceiptShape(valid, LaterCombatPolicy.C11_ELITE), "valid elite receipt shape");
        check(LaterCombatPolicy.validEliteReceiptShape(new EliteContributionReceipt(event,
                        "c11_frost_elite_encounter", LaterCombatPolicy.C11_ELITE.siteRef(), WORLD, LEASE, "lease-policy",
                        "wastelandprogression:event_mob", mobs, Set.of(QA1, QA2), Map.of(QA1, 20), 1_000L, 2_000L),
                LaterCombatPolicy.C11_ELITE),
                "zero-damage joined participant is allowed and carries no weight");
        check(!LaterCombatPolicy.validEliteReceiptShape(new EliteContributionReceipt(event,
                        "c11_frost_elite_encounter", LaterCombatPolicy.C11_ELITE.siteRef(), WORLD, LEASE, "lease-policy",
                        "wastelandprogression:event_mob",
                        List.of(new EliteMobEvidence(new UUID(0L, 11L), "FROST", false)),
                        Set.of(QA1), Map.of(QA1, 30), 1_000L, 2_000L), LaterCombatPolicy.C11_ELITE),
                "mob not really dead rejected");
        check(!LaterCombatPolicy.validEliteReceiptShape(new EliteContributionReceipt(event,
                        "c11_frost_elite_encounter", LaterCombatPolicy.C11_ELITE.siteRef(), WORLD, LEASE, "lease-policy",
                        "wastelandprogression:event_mob",
                        List.of(new EliteMobEvidence(new UUID(0L, 11L), "TANK", true)),
                        Set.of(QA1), Map.of(QA1, 30), 1_000L, 2_000L), LaterCombatPolicy.C11_ELITE),
                "variant outside frozen pool rejected");
        check(!LaterCombatPolicy.validEliteReceiptShape(new EliteContributionReceipt(event,
                        "c11_frost_elite_encounter", LaterCombatPolicy.C11_ELITE.siteRef(), WORLD, LEASE, "lease-policy",
                        "wastelandprogression:event_mob", mobs, Set.of(QA1), Map.of(QA1, 30, QA2, 10),
                        1_000L, 2_000L), LaterCombatPolicy.C11_ELITE),
                "weight for non-participant rejected");
        check(!LaterCombatPolicy.validEliteReceiptShape(new EliteContributionReceipt(event,
                        "c11_frost_elite_encounter", LaterCombatPolicy.C11_ELITE.siteRef(), WORLD, LEASE, "lease-policy",
                        "wastelandprogression:event_mob", mobs, Set.of(QA1),
                        Map.of(QA1, 100_001), 1_000L, 2_000L), LaterCombatPolicy.C11_ELITE),
                "elite weight over bound rejected");
        check(!LaterCombatPolicy.validEliteReceiptShape(new EliteContributionReceipt(event,
                        "c11_frost_elite_encounter", "old_signal_station", WORLD, LEASE, "lease-policy",
                        "wastelandprogression:event_mob", mobs, Set.of(QA1), Map.of(QA1, 30), 1_000L, 2_000L),
                LaterCombatPolicy.C11_ELITE),
                "site outside frozen target rejected");
        check(!LaterCombatPolicy.validEliteReceiptShape(new EliteContributionReceipt(event,
                        "c11_frost_elite_encounter", LaterCombatPolicy.C11_ELITE.siteRef(), WORLD, LEASE, "lease-policy",
                        "wastelandprogression:event_mob", mobs, Set.of(QA1), Map.of(QA1, 30),
                        1_000L, 1_000L + LaterCombatPolicy.MAX_ELITE_DURATION_MS + 1L), LaterCombatPolicy.C11_ELITE),
                "elite event exceeding duration bound rejected");
        check(!LaterCombatPolicy.validEliteReceiptShape(new EliteContributionReceipt(event,
                        "c11_frost_elite_encounter", LaterCombatPolicy.C11_ELITE.siteRef(), WORLD, LEASE, "lease-policy",
                        "wastelandprogression:event_mob",
                        List.of(mobs.get(0), mobs.get(1), new EliteMobEvidence(new UUID(0L, 13L), "VETERAN", true),
                                new EliteMobEvidence(new UUID(0L, 14L), "VETERAN", true)),
                        Set.of(QA1), Map.of(QA1, 30), 1_000L, 2_000L), LaterCombatPolicy.C11_ELITE),
                "elite mob count over phase bound rejected");
    }

    // ------------------------------------------------------------------ scenario A: C13 shared defense + cold read/tamper

    private static void scenarioC13SharedDefenseAndColdRead(Path dir, Path packets, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        Path ledgerPath = dir.resolve("c13-shared-defense.ledger");
        UUID eventUuid = new UUID(0x1313L, 0xA1L);
        Map<UUID, Integer> expectedWeights = Map.of(QA1, 3, QA2, 1);
        try (SeasonLedger ledger = openThrough(ledgerPath, packets, fullSeason, 13)) {
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 13, 2);
            check(ledger.currentActiveStage(13) == 3, "C13 stage 3 active");
            LaterChapterEngine engine = engine(ledger, 13);
            Era1C4Engine.DefenseReceiptAuthority authority = defenseAuthority("lease-c13");

            // Explicit ledger allowlist refuses arbitrary goal/chapter/site/world with zero writes.
            SeasonDefenseReceipt wrongGoal = defenseReceipt(new UUID(0x1313L, 0xA2L), "c4_defense_hold",
                    "candidate_w1_west_hub", WORLD, "lease-c13", Set.of(QA1, QA2), 3, 1, 2, 2);
            SeasonDefenseReceipt wrongSite = defenseReceipt(new UUID(0x1313L, 0xA3L), "c13_grid_crisis_drill",
                    "old_signal_station", WORLD, "lease-c13", Set.of(QA1, QA2), 3, 1, 2, 2);
            SeasonDefenseReceipt wrongWorld = defenseReceipt(new UUID(0x1313L, 0xA4L), "c13_grid_crisis_drill",
                    "candidate_w1_west_hub", "nether", "lease-c13", Set.of(QA1, QA2), 3, 1, 2, 2);
            SeasonDefenseReceipt good = defenseReceipt(eventUuid, "c13_grid_crisis_drill",
                    "candidate_w1_west_hub", WORLD, "lease-c13", Set.of(QA1, QA2), 3, 1, 2, 2);
            check(ledger.creditSharedDefenseContribution(13, wrongGoal) == 0
                            && ledger.creditSharedDefenseContribution(12, good) == 0
                            && ledger.creditSharedDefenseContribution(13, wrongSite) == 0
                            && ledger.creditSharedDefenseContribution(13, wrongWorld) == 0,
                    "shared ledger refuses wrong goal/chapter/site/world for C13 defense");
            check(ledger.goalCount(13, "c13_grid_crisis_drill") == 0
                            && ledger.sharedGoalWeights(13, "c13_grid_crisis_drill").isEmpty(),
                    "rejected C13 defense attempts write zero progress/weights");

            // Engine: non-QA bystander and bad lease fail closed before any write.
            SeasonDefenseReceipt bystander = defenseReceipt(new UUID(0x1313L, 0xA5L), "c13_grid_crisis_drill",
                    "candidate_w1_west_hub", WORLD, "lease-c13", Set.of(QA1, OUTSIDER), 4, 0, 2, 2);
            check("NON_WHITELISTED_PARTICIPANT".equals(
                            engine.onDefenseSuccess("c13_grid_crisis_drill", bystander, authority, proof(3)).main().code()),
                    "non-QA bystander in C13 defense receipt rejected");
            check(ledger.creditSharedDefenseContribution(13, bystander) == 0
                            && ledger.goalCount(13, "c13_grid_crisis_drill") == 0,
                    "ledger independently rejects non-QA bystander receipt");
            check("DEFENSE_LEASE_UNVERIFIED".equals(
                            engine.onDefenseSuccess("c13_grid_crisis_drill", good, defenseAuthority("lease-other"), proof(3)).main().code()),
                    "C13 defense requires real lease authority");

            // Real multi-participant shared target=1 credit (3/1 kill weights, optional zero-damage bonus).
            DefenseOutcome outcome = engine.onDefenseSuccess("c13_grid_crisis_drill", good, authority, proof(3));
            check(outcome.main().credited() && outcome.main().delta() == 1
                            && "OK".equals(outcome.main().code()) && !outcome.main().chapterCompleted(),
                    "C13 defense shared target=1 credited");
            check(outcome.optional().credited() && ledger.goalCount(13, "c13_opt_zero_drill_damage") == 1,
                    "C13 optional zero-core-damage condition keeps evidence-gated weight-0 credit");
            check(ledger.goalCount(13, "c13_grid_crisis_drill") == 1
                            && ledger.sharedGoalWeights(13, "c13_grid_crisis_drill").equals(expectedWeights),
                    "C13 shared defense preserves both real participant kill weights 3/1 (no top-killer fallback)");
            check(ledger.eventDedupKey("c13:defense:c13_grid_crisis_drill:" + eventUuid).isPresent()
                            && !ledger.hasEventDedupKey("c4:defense:c4_defense_hold:" + eventUuid)
                            && !ledger.hasEventDedupKey("c8:defense:c8_signal_station_defense:" + eventUuid)
                            && !ledger.hasEventDedupKey("c16:defense:c16_dawn_defense_phase:" + eventUuid),
                    "C13 shared defense uses its own c13:defense namespace only");
            check(ledger.sharedGoalWeights(4, "c4_defense_hold").isEmpty()
                            && ledger.sharedGoalWeights(8, "c8_signal_station_defense").isEmpty()
                            && ledger.sharedGoalWeights(13, "c13_grid_crisis_drill").size() == 2,
                    "C13 credit never writes C4/C8 targets");
            check(ledger.frozenRules(13).orElseThrow().sharedPool().isEmpty(),
                    "C13 active reward pool stays empty (no extra daily pool)");

            // Replay/duplicate and normal+shared write refusal after completion.
            DefenseOutcome replay = engine.onDefenseSuccess("c13_grid_crisis_drill", good, authority, proof(3));
            check(!replay.main().credited() && "ALREADY_CREDITED".equals(replay.main().code()), "C13 replay rejected");
            check(ledger.creditSharedDefenseContribution(13, good) == 0
                            && ledger.creditObservation(13, "c13_grid_crisis_drill", QA1, "normal-after-c13", 1) == 0
                            && ledger.goalCount(13, "c13_grid_crisis_drill") == 1
                            && ledger.sharedGoalWeights(13, "c13_grid_crisis_drill").equals(expectedWeights),
                    "duplicate/normal-after-shared adds no extra write");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, LaterChaptersDataDrivenTest.SEASON_ID)) {
            check(reopened.goalCount(13, "c13_grid_crisis_drill") == 1
                            && reopened.sharedGoalWeights(13, "c13_grid_crisis_drill").equals(expectedWeights),
                    "cold read preserves C13 shared weights and count=1");
        }
        // Focused cold-read tamper negatives (valid checksum, bad semantics -> CORRUPT).
        tamper(ledgerPath, dir.resolve("tamper-c13-cross-prefix.ledger"), kv ->
                kv.put("e.c16:defense:c16_dawn_defense_phase:" + eventUuid, "1"),
                "same event UUID under another target prefix is CORRUPT");
        tamper(ledgerPath, dir.resolve("tamper-c13-mixed.ledger"), kv ->
                kv.put("contrib.c13.c13_grid_crisis_drill." + QA1, "1"),
                "mixed normal + shared contributions on same goal is CORRUPT");
        tamper(ledgerPath, dir.resolve("tamper-c13-missing-event.ledger"), kv ->
                kv.remove("e.c13:defense:c13_grid_crisis_drill:" + eventUuid),
                "shared group missing its event evidence is CORRUPT");
        tamper(ledgerPath, dir.resolve("tamper-c13-overweight.ledger"), kv ->
                kv.put("shared.c13.c13_grid_crisis_drill." + QA1, "25"),
                "defense shared weight over 24-mob bound is CORRUPT");
    }

    // ------------------------------------------------------------------ scenario Z: zero-damage participant

    private static void scenarioZeroParticipantAndBystander(Path dir, Path packets, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        Path ledgerPath = dir.resolve("c13-zero.ledger");
        try (SeasonLedger ledger = openThrough(ledgerPath, packets, fullSeason, 13)) {
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 13, 2);
            LaterChapterEngine engine = engine(ledger, 13);
            Era1C4Engine.DefenseReceiptAuthority authority = defenseAuthority("lease-c13");
            // QA2 joined but dealt zero kills/damage: only QA1 (4 kills) carries shared weight.
            SeasonDefenseReceipt zeroQa2 = defenseReceipt(new UUID(0x1313L, 0xB1L), "c13_grid_crisis_drill",
                    "candidate_w1_west_hub", WORLD, "lease-c13", Set.of(QA1, QA2), 4, 0, 2, 2);
            DefenseOutcome outcome = engine.onDefenseSuccess("c13_grid_crisis_drill", zeroQa2, authority, proof(3));
            check(outcome.main().credited(), "zero-damage joined participant defense still completes shared target=1");
            Map<UUID, Integer> weights = ledger.sharedGoalWeights(13, "c13_grid_crisis_drill");
            check(weights.size() == 1 && weights.getOrDefault(QA1, 0) == 4 && !weights.containsKey(QA2),
                    "zero-damage participant QA2 gets no weight (not written as shared contributor)");
        }
    }

    // ------------------------------------------------------------------ scenario M: normal -> shared refusal

    private static void scenarioMixedNormalSharedPrevention(Path dir, Path packets, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        Path ledgerPath = dir.resolve("c13-normal-first.ledger");
        try (SeasonLedger ledger = openThrough(ledgerPath, packets, fullSeason, 13)) {
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 13, 2);
            check(ledger.creditObservation(13, "c13_grid_crisis_drill", QA1, "normal-pre-c13", 1) == 1,
                    "normal observation credits C13 defense goal first");
            SeasonDefenseReceipt shared = defenseReceipt(new UUID(0x1313L, 0xC1L), "c13_grid_crisis_drill",
                    "candidate_w1_west_hub", WORLD, "lease-c13", Set.of(QA1, QA2), 3, 1, 2, 2);
            check(ledger.creditSharedDefenseContribution(13, shared) == 0
                            && ledger.sharedGoalWeights(13, "c13_grid_crisis_drill").isEmpty()
                            && ledger.goalCount(13, "c13_grid_crisis_drill") == 1
                            && !ledger.eventDedupKey("c13:defense:c13_grid_crisis_drill:" + shared.eventId()).isPresent(),
                    "already normal-credited target refuses shared write (no mixed progress)");
        }
    }

    // ------------------------------------------------------------------ scenario E/B: elite shared + cross-chapter replay + C16 sequencing

    private static void scenarioEliteSharedAndC16Sequencing(Path dir, Path packets, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        Path c11Path = dir.resolve("c11-elite-shared.ledger");
        UUID eliteEvent = new UUID(0x1111L, 0xD1L);
        Map<UUID, Integer> expectedElite = Map.of(QA1, 30, QA2, 10);
        try (SeasonLedger ledger = openThrough(c11Path, packets, fullSeason, 11)) {
            LaterChapterEngine engine = engine(ledger, 11);
            check("STAGE_NOT_OPEN".equals(engine.onEliteEvent("c11_frost_elite_encounter", null, null, proof(2)).code()),
                    "C11 elite stage 3 closed before stage 2 completes");
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 11, 2);

            EliteContributionReceipt good = eliteReceipt(eliteEvent, "c11_frost_elite_encounter",
                    LaterCombatPolicy.C11_ELITE.siteRef(), "lease-c11",
                    List.of(new EliteMobEvidence(new UUID(0L, 1101L), "FROST", true),
                            new EliteMobEvidence(new UUID(0L, 1102L), "MINER", true)),
                    Set.of(QA1, QA2), Map.of(QA1, 30, QA2, 10), 1_000L, 2_000L);
            EliteContributionAuthority authority = eliteAuthority();
            check("ELITE_NATIVE_ADAPTER_PENDING".equals(
                            engine.onEliteEvent("c11_frost_elite_encounter", good, null, proof(2)).code()),
                    "C11 elite blocked without real authority");
            EliteContributionReceipt badVariant = eliteReceipt(new UUID(0x1111L, 0xD2L), "c11_frost_elite_encounter",
                    LaterCombatPolicy.C11_ELITE.siteRef(), "lease-c11",
                    List.of(new EliteMobEvidence(new UUID(0L, 1111L), "TANK", true)),
                    Set.of(QA1), Map.of(QA1, 30), 1_000L, 2_000L);
            check("INVALID_ELITE_RECEIPT".equals(
                            engine.onEliteEvent("c11_frost_elite_encounter", badVariant, authority, proof(2)).code()),
                    "C11 elite variant outside frozen pool rejected");
            EliteContributionReceipt outsider = eliteReceipt(new UUID(0x1111L, 0xD3L), "c11_frost_elite_encounter",
                    LaterCombatPolicy.C11_ELITE.siteRef(), "lease-c11",
                    List.of(new EliteMobEvidence(new UUID(0L, 1121L), "FROST", true)),
                    Set.of(QA1, OUTSIDER), Map.of(QA1, 30), 1_000L, 2_000L);
            check("NON_WHITELISTED_PARTICIPANT".equals(
                            engine.onEliteEvent("c11_frost_elite_encounter", outsider, authority, proof(2)).code())
                            && ledger.creditSharedEliteContribution(11, outsider) == 0,
                    "non-QA bystander elite receipt rejected by engine and ledger");
            EliteContributionReceipt wrongSite = eliteReceipt(new UUID(0x1111L, 0xD4L), "c11_frost_elite_encounter",
                    "old_signal_station", "lease-c11",
                    List.of(new EliteMobEvidence(new UUID(0L, 1131L), "FROST", true)),
                    Set.of(QA1), Map.of(QA1, 30), 1_000L, 2_000L);
            check(ledger.creditSharedEliteContribution(11, wrongSite) == 0
                            && ledger.creditSharedEliteContribution(11, goodEliteReceiptWithGoal(new UUID(0x1111L, 0xD5L),
                            "c15_joint_elite_operation", LaterCombatPolicy.C15_ELITE.siteRef())) == 0,
                    "shared elite ledger refuses wrong site/goal/chapter with zero writes");
            EliteContributionReceipt nonParticipantWeight = eliteReceipt(new UUID(0x1111L, 0xD6L),
                    "c11_frost_elite_encounter", LaterCombatPolicy.C11_ELITE.siteRef(), "lease-c11",
                    List.of(new EliteMobEvidence(new UUID(0L, 1141L), "FROST", true)),
                    Set.of(QA1), Map.of(QA1, 30, QA2, 10), 1_000L, 2_000L);
            check("INVALID_ELITE_RECEIPT".equals(
                            engine.onEliteEvent("c11_frost_elite_encounter", nonParticipantWeight, authority, proof(2)).code())
                            && ledger.creditSharedEliteContribution(11, nonParticipantWeight) == 0,
                    "weight for non-participant rejected by engine and ledger");
            check(ledger.goalCount(11, "c11_frost_elite_encounter") == 0
                            && ledger.sharedGoalWeights(11, "c11_frost_elite_encounter").isEmpty(),
                    "all rejected C11 elite attempts write zero progress/weights");

            LaterResult result = engine.onEliteEvent("c11_frost_elite_encounter", good, authority, proof(2));
            check(result.credited() && result.delta() == 1 && "OK".equals(result.code()),
                    "C11 elite shared target=1 credited by real effective-damage weights");
            check(ledger.goalCount(11, "c11_frost_elite_encounter") == 1
                            && ledger.sharedGoalWeights(11, "c11_frost_elite_encounter").equals(expectedElite),
                    "C11 elite preserves both real participants effective-damage weights 30/10");
            check(ledger.eventDedupKey("c11:elite:c11_frost_elite_encounter:" + eliteEvent).isPresent()
                            && !ledger.hasEventDedupKey("c13:defense:c13_grid_crisis_drill:" + eliteEvent),
                    "C11 elite uses its own c11:elite namespace only");
            check(ledger.frozenRules(11).orElseThrow().sharedPool().isEmpty(),
                    "C11 active reward pool stays empty (no extra daily pool)");
            LaterResult replay = engine.onEliteEvent("c11_frost_elite_encounter", good, authority, proof(2));
            check(!replay.credited() && "ALREADY_CREDITED".equals(replay.code())
                            && ledger.creditSharedEliteContribution(11, good) == 0
                            && ledger.creditObservation(11, "c11_frost_elite_encounter", QA1, "normal-after-c11", 1) == 0
                            && ledger.sharedGoalWeights(11, "c11_frost_elite_encounter").equals(expectedElite),
                    "C11 elite replay/normal-after-shared adds no extra write");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(c11Path, LaterChaptersDataDrivenTest.SEASON_ID)) {
            check(reopened.goalCount(11, "c11_frost_elite_encounter") == 1
                            && reopened.sharedGoalWeights(11, "c11_frost_elite_encounter").equals(expectedElite),
                    "cold read preserves C11 elite shared weights");
        }
        tamper(c11Path, dir.resolve("tamper-c11-overweight.ledger"), kv ->
                kv.put("shared.c11.c11_frost_elite_encounter." + QA1, "100001"),
                "elite shared weight over bound is CORRUPT");
        tamper(c11Path, dir.resolve("tamper-c11-mixed.ledger"), kv ->
                kv.put("contrib.c11.c11_frost_elite_encounter." + QA1, "1"),
                "elite goal mixed normal + shared contributions is CORRUPT");
        tamper(c11Path, dir.resolve("tamper-c11-cross-prefix.ledger"), kv ->
                kv.put("e.c15:elite:c15_joint_elite_operation:" + eliteEvent, "1"),
                "elite event UUID reused across targets is CORRUPT");

        // ---- scenario B: C13 defense -> C15 elite -> C16 defense/boss cross-chapter replay & sequencing
        Path chainPath = dir.resolve("cross-chapter-chain.ledger");
        UUID sharedUuid = new UUID(0x1616L, 0xE1L);
        UUID c16DefenseUuid = new UUID(0x1616L, 0xE2L);
        UUID c16BossUuid = new UUID(0x1616L, 0xE3L);
        try (SeasonLedger ledger = openThrough(chainPath, packets, fullSeason, 13)) {
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 13, 2);
            LaterChapterEngine engine13 = engine(ledger, 13);
            SeasonDefenseReceipt c13Def = defenseReceipt(sharedUuid, "c13_grid_crisis_drill",
                    "candidate_w1_west_hub", WORLD, "lease-c13", Set.of(QA1, QA2), 3, 1, 2, 2);
            check(engine13.onDefenseSuccess("c13_grid_crisis_drill", c13Def, defenseAuthority("lease-c13"), proof(3))
                            .main().credited(),
                    "chain: C13 defense shared credit");
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 13, Integer.MAX_VALUE);
            check(ledger.isChapterCompleted(13), "chain: C13 completed");

            openChapter(ledger, packets, fullSeason, 14);
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 14, Integer.MAX_VALUE);
            check(ledger.isChapterCompleted(14), "chain: C14 completed");

            openChapter(ledger, packets, fullSeason, 15);
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 15, 2);
            LaterChapterEngine engine15 = engine(ledger, 15);
            // Same event UUID as C13 defense must never be reused for the C15 elite target.
            EliteContributionReceipt c15Replay = eliteReceipt(sharedUuid, "c15_joint_elite_operation",
                    LaterCombatPolicy.C15_ELITE.siteRef(), "lease-c15",
                    List.of(new EliteMobEvidence(new UUID(0L, 1501L), "TANK", true),
                            new EliteMobEvidence(new UUID(0L, 1502L), "FROST", true)),
                    Set.of(QA1, QA2), Map.of(QA1, 30, QA2, 10), 1_000L, 2_000L);
            check("ALREADY_CREDITED".equals(
                            engine15.onEliteEvent("c15_joint_elite_operation", c15Replay, eliteAuthority(), proof(3)).code())
                            && ledger.creditSharedEliteContribution(15, c15Replay) == 0
                            && ledger.goalCount(15, "c15_joint_elite_operation") == 0
                            && ledger.sharedGoalWeights(15, "c15_joint_elite_operation").isEmpty(),
                    "cross-chapter/cross-target event UUID replay rejected (C13 defense -> C15 elite)");

            // Bystander rejected; then QA2 joins with zero effective damage -> only QA1 weighted.
            EliteContributionReceipt c15Bystander = eliteReceipt(new UUID(0x1515L, 0xF1L), "c15_joint_elite_operation",
                    LaterCombatPolicy.C15_ELITE.siteRef(), "lease-c15",
                    List.of(new EliteMobEvidence(new UUID(0L, 1511L), "TANK", true)),
                    Set.of(QA1, OUTSIDER), Map.of(QA1, 30), 1_000L, 2_000L);
            check("NON_WHITELISTED_PARTICIPANT".equals(
                            engine15.onEliteEvent("c15_joint_elite_operation", c15Bystander, eliteAuthority(), proof(3)).code())
                            && ledger.creditSharedEliteContribution(15, c15Bystander) == 0,
                    "C15 bystander elite receipt rejected");
            EliteContributionReceipt c15Zero = eliteReceipt(new UUID(0x1515L, 0xF2L), "c15_joint_elite_operation",
                    LaterCombatPolicy.C15_ELITE.siteRef(), "lease-c15",
                    List.of(new EliteMobEvidence(new UUID(0L, 1521L), "TANK", true),
                            new EliteMobEvidence(new UUID(0L, 1522L), "VETERAN", true)),
                    Set.of(QA1, QA2), Map.of(QA1, 30), 1_000L, 2_000L);
            check(engine15.onEliteEvent("c15_joint_elite_operation", c15Zero, eliteAuthority(), proof(3)).credited(),
                    "C15 elite with zero-damage joined participant completes shared target=1");
            Map<UUID, Integer> c15Weights = ledger.sharedGoalWeights(15, "c15_joint_elite_operation");
            check(c15Weights.size() == 1 && c15Weights.getOrDefault(QA1, 0) == 30 && !c15Weights.containsKey(QA2),
                    "C15 zero-damage participant QA2 carries no shared weight");
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 15, Integer.MAX_VALUE);
            check(ledger.isChapterCompleted(15), "chain: C15 completed");

            openChapter(ledger, packets, fullSeason, 16);
            LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, 16, 2);
            LaterChapterEngine engine16 = engine(ledger, 16);
            // C16 sequencing: Boss requires real completed defense lease phase before acquiring anything.
            check("PREREQUISITES_INCOMPLETE".equals(
                            engine16.onEliteEvent("c16_dawn_boss_phase", null, null, proof(3)).code()),
                    "C16 boss stage refused before defense phase completed");
            // Reusing C13 defense event UUID for C16 defense must be rejected.
            SeasonDefenseReceipt c16Replay = defenseReceipt(sharedUuid, "c16_dawn_defense_phase",
                    "TBD_FIELD_SURVEY_C16_DAWN_MONUMENT", WORLD, "lease-c16", Set.of(QA1, QA2), 3, 1, 2, 2);
            check("ALREADY_CREDITED".equals(
                            engine16.onDefenseSuccess("c16_dawn_defense_phase", c16Replay,
                                    defenseAuthority("lease-c16"), proof(3)).main().code())
                            && ledger.creditSharedDefenseContribution(16, c16Replay) == 0
                            && ledger.goalCount(16, "c16_dawn_defense_phase") == 0
                            && ledger.sharedGoalWeights(16, "c16_dawn_defense_phase").isEmpty(),
                    "cross-chapter event UUID replay rejected (C13 defense -> C16 defense)");
            SeasonDefenseReceipt c16Def = defenseReceipt(c16DefenseUuid, "c16_dawn_defense_phase",
                    "TBD_FIELD_SURVEY_C16_DAWN_MONUMENT", WORLD, "lease-c16", Set.of(QA1, QA2), 3, 1, 2, 2);
            DefenseOutcome c16DefOutcome = engine16.onDefenseSuccess("c16_dawn_defense_phase", c16Def,
                    defenseAuthority("lease-c16"), proof(3));
            check(c16DefOutcome.main().credited() && c16DefOutcome.optional().credited()
                            && ledger.goalCount(16, "c16_dawn_defense_phase") == 1
                            && ledger.sharedGoalWeights(16, "c16_dawn_defense_phase").equals(Map.of(QA1, 3, QA2, 1)),
                    "C16 defense shared weights 3/1 credited before boss");
            // Only after real defense completion is the Boss goal open; then shared weights 25/5.
            EliteContributionReceipt c16Boss = eliteReceipt(c16BossUuid, "c16_dawn_boss_phase",
                    LaterCombatPolicy.C16_ELITE.siteRef(), "lease-c16-boss",
                    List.of(new EliteMobEvidence(new UUID(0L, 1601L), "VETERAN", true),
                            new EliteMobEvidence(new UUID(0L, 1602L), "TANK", true)),
                    Set.of(QA1, QA2), Map.of(QA1, 25, QA2, 5), 1_000L, 2_000L);
            LaterResult boss = engine16.onEliteEvent("c16_dawn_boss_phase", c16Boss, eliteAuthority(), proof(3));
            check(boss.credited() && ledger.goalCount(16, "c16_dawn_boss_phase") == 1
                            && ledger.sharedGoalWeights(16, "c16_dawn_boss_phase").equals(Map.of(QA1, 25, QA2, 5)),
                    "C16 boss shared weights 25/5 credited only after C16 defense lease phase");
            check(ledger.goalCount(16, "c16_dawn_defense_phase") == 1
                            && ledger.sharedGoalWeights(16, "c16_dawn_defense_phase").equals(Map.of(QA1, 3, QA2, 1))
                            && !ledger.isChapterCompleted(16),
                    "both C16 shared targets persist separately; stage 4 remains open");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(chainPath, LaterChaptersDataDrivenTest.SEASON_ID)) {
            check(reopened.sharedGoalWeights(16, "c16_dawn_defense_phase").equals(Map.of(QA1, 3, QA2, 1))
                            && reopened.sharedGoalWeights(16, "c16_dawn_boss_phase").equals(Map.of(QA1, 25, QA2, 5))
                            && reopened.sharedGoalWeights(13, "c13_grid_crisis_drill").equals(Map.of(QA1, 3, QA2, 1)),
                    "cold read preserves C13 + both C16 shared target weights");
        }
        tamper(chainPath, dir.resolve("tamper-c16-defense-to-boss-prefix.ledger"), kv ->
                kv.put("e.c16:elite:c16_dawn_boss_phase:" + c16DefenseUuid, "1"),
                "C16 defense UUID under boss elite prefix is CORRUPT");
    }

    // ------------------------------------------------------------------ helpers

    private static LaterChapterEngine engine(SeasonLedger ledger, int chapterId) {
        return new LaterChapterEngine(ledger, chapterId, TerritoryPolicy.NO_LANDCLAIM,
                LaterChaptersDataDrivenTest.recipePolicy(), false);
    }

    private static OpenProof proof(int era) {
        return LaterChaptersDataDrivenTest.proof(era);
    }

    private static void openChapter(SeasonLedger ledger, Path packets, Path fullSeason, int chapterId) {
        LaterChapterModels.CompiledLater compiled = LaterChaptersDataDrivenTest.compile(packets, fullSeason, chapterId);
        LaterOpenGate.Decision opened = LaterOpenGate.tryOpen(ledger, compiled.frozenRules(),
                proof(LaterChapterModels.eraOf(chapterId)));
        check(opened.opened() && "OPENED".equals(opened.code()),
                "open C" + chapterId + ": " + opened.code() + " " + opened.message());
    }

    /** Opens chapters 9..targetChapter with the real gate, completing each prior chapter via setup credits. */
    private static SeasonLedger openThrough(Path ledgerPath, Path packets, Path fullSeason, int targetChapter)
            throws Exception {
        Files.createDirectories(ledgerPath.toAbsolutePath().getParent());
        SeasonLedger ledger = LaterChaptersDataDrivenTest.openC1ToC8(ledgerPath, packets, fullSeason);
        try {
            LaterChaptersDataDrivenTest.InMemoryDifficulty difficulty =
                    new LaterChaptersDataDrivenTest.InMemoryDifficulty(1);
            SeasonEraTransitionAdapter adapter = new SeasonEraTransitionAdapter(ledger, difficulty);
            LaterChaptersDataDrivenTest.advance(adapter, ledger, 1, 2);
            for (int ch = 9; ch < targetChapter; ch++) {
                if (ch == 13) LaterChaptersDataDrivenTest.advance(adapter, ledger, 2, 3);
                openChapter(ledger, packets, fullSeason, ch);
                LaterChaptersDataDrivenTest.completeMandatoryThroughStage(ledger, ch, Integer.MAX_VALUE);
                check(ledger.isChapterCompleted(ch), "setup C" + ch + " completed");
            }
            if (targetChapter >= 13) LaterChaptersDataDrivenTest.advance(adapter, ledger, 2, 3);
            openChapter(ledger, packets, fullSeason, targetChapter);
            return ledger;
        } catch (Exception | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    private static Era1C4Engine.DefenseReceiptAuthority defenseAuthority(String leaseId) {
        return new Era1C4Engine.DefenseReceiptAuthority() {
            @Override
            public boolean verifyDefenseLease(SeasonDefenseReceipt receipt) {
                return receipt != null && leaseId.equals(receipt.leaseId());
            }

            @Override
            public boolean verifySiteBinding(SeasonDefenseReceipt receipt, String expectedSiteRef,
                                             String expectedWorld) {
                return receipt != null && expectedSiteRef.equals(receipt.siteId())
                        && expectedWorld.equals(receipt.world());
            }

            @Override
            public boolean verifyZeroCoreDamage(SeasonDefenseReceipt receipt) {
                return receipt != null && !receipt.coreBreached() && verifyDefenseLease(receipt);
            }
        };
    }

    private static EliteContributionAuthority eliteAuthority() {
        return (receipt, expectedGoal, expectedSite, expectedWorld) -> receipt != null
                && expectedGoal.equals(receipt.chapterGoalId())
                && expectedSite.equals(receipt.siteId())
                && expectedWorld.equals(receipt.worldName());
    }

    private static SeasonDefenseReceipt defenseReceipt(UUID eventId, String goalId, String siteId, String world,
                                                       String leaseId, Set<UUID> participants,
                                                       int qa1Kills, int qa2Kills, int waves, int perWave) {
        LinkedHashMap<UUID, UUID> kills = new LinkedHashMap<>();
        long seq = 1L;
        for (int i = 0; i < qa1Kills; i++) kills.put(new UUID(0L, seq++), QA1);
        for (int i = 0; i < qa2Kills; i++) kills.put(new UUID(0L, seq++), QA2);
        return new SeasonDefenseReceipt(eventId, goalId, siteId, world, leaseId, 1_000L, 5_000L,
                participants, kills, waves, perWave, false);
    }

    private static EliteContributionReceipt eliteReceipt(UUID eventId, String goalId, String siteId, String leaseId,
                                                         List<EliteMobEvidence> mobs, Set<UUID> participants,
                                                         Map<UUID, Integer> weights, long startedAtMs,
                                                         long completedAtMs) {
        return new EliteContributionReceipt(eventId, goalId, siteId, WORLD, LEASE, leaseId,
                "wastelandprogression:event_mob", mobs, participants, weights, startedAtMs, completedAtMs);
    }

    private static EliteContributionReceipt goodEliteReceiptWithGoal(UUID eventId, String goalId, String siteId) {
        return eliteReceipt(eventId, goalId, siteId, "lease-c11",
                List.of(new EliteMobEvidence(new UUID(0L, 1151L), "FROST", true)),
                Set.of(QA1), Map.of(QA1, 30), 1_000L, 2_000L);
    }

    private static void tamper(Path source, Path target, Consumer<TreeMap<String, String>> mutate, String msg)
            throws Exception {
        String body = DurableCanonicalStore.readBodyReadOnly(source);
        TreeMap<String, String> kv = CanonicalKV.decode(SeasonLedger.HEADER, body);
        mutate.accept(kv);
        Files.write(target, DurableCanonicalStore.frameCanonicalBody(
                CanonicalKV.encode(SeasonLedger.HEADER, kv)));
        boolean corrupt = false;
        try (SeasonLedger ignored = SeasonLedger.openExisting(target, LaterChaptersDataDrivenTest.SEASON_ID)) {
            // opened despite tamper
        } catch (DurableCanonicalStore.StoreException ex) {
            corrupt = ex.reason() == DurableCanonicalStore.Reason.CORRUPT;
        }
        check(corrupt, msg);
    }
}
