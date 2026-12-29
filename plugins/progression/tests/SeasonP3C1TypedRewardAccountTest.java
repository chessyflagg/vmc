package io.wasteland.progression;

import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1JsonLoader;
import io.wasteland.progression.era1.Era1Models;
import io.wasteland.progression.season.*;
import io.wasteland.progression.season.AccountEntitlementLedger.*;
import io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.DeliveryGateway;
import static io.wasteland.progression.season.TypedChapterRewardModels.qualifyTier;
import io.wasteland.progression.season.TypedChapterRewardModels.*;
import io.wasteland.progression.season.TypedRewardCoordinator.ChoiceClaimCode;
import io.wasteland.progression.season.TypedRewardCoordinator.MaterialReconcileVerdict;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * P3-C1 comprehensive test suite:
 * 1. Exact rational tier qualification (9.999/10/34.999/35, solo=100, multi-player fixed 100, no triple-45).
 * 2. Real frozen era1-content.json C1 settlement: pool + tier choice + guaranteed memento, immune to runtime edits,
 *    and backward compatibility for unbound P3-A fixtures (zero fabricated choices).
 * 3. Mixed material+coupon parent/child idempotency, partial child failure, locked choice cold reload,
 *    and idempotent account-grant recovery when SeasonLedger finalize fails.
 * 4. AccountEntitlementLedger: cross-season durability, TPA_COOLDOWN_COUPON no holding cap,
 *    bad/stub/overflow rejection, reserve/commit/release no double-spend, crash pending, fault rollback, own-UUID view.
 * 5. EraRankRewardPlanner: 3/1/1 top-3, deterministic tie-break, no fill empty ranks, confirmed era only, no 5th era.
 */
public final class SeasonP3C1TypedRewardAccountTest {

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static final UUID P1 = UUID.fromString("11111111-0000-4000-8000-000000000001");
    private static final UUID P2 = UUID.fromString("22222222-0000-4000-8000-000000000002");
    private static final UUID P3 = UUID.fromString("33333333-0000-4000-8000-000000000003");
    private static final UUID P4 = UUID.fromString("44444444-0000-4000-8000-000000000004");

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Path.of(args[0]);
        Path era1Json = Path.of(args[1]);
        Files.createDirectories(tmpRoot);

        testExactRationalThresholdsAndExclusivity();
        testFrozenEra1C1SettlementAndUnboundCompat(tmpRoot.resolve("c1-frozen"), era1Json);
        testMixedMaterialCouponPartialFailureAndIdempotentRecovery(tmpRoot.resolve("c1-mixed"));
        testAccountEntitlementLedgerNoCapConsumeAndFaults(tmpRoot.resolve("c1-account"));
        testAccountLedgerValidChecksumSemanticCorruptionsRejected(tmpRoot.resolve("c1-acct-corrupt"));
        testEraRankRewardPlannerTop3AndDeterministicTies(tmpRoot.resolve("c1-era-rank"));

        System.out.println("P3C1_TYPED_REWARD_ACCOUNT_TESTS_OK assertions=" + assertions);
    }

    // 1. Exact rational tier qualification boundaries
    private static void testExactRationalThresholdsAndExclusivity() {
        check(qualifyTier(BigInteger.valueOf(9999), BigInteger.valueOf(1000)) == TierQualification.NONE, "9.999 -> NONE");
        check(qualifyTier(BigInteger.valueOf(10), BigInteger.ONE) == TierQualification.TIER_10, "10 -> TIER_10");
        check(qualifyTier(BigInteger.valueOf(34999), BigInteger.valueOf(1000)) == TierQualification.TIER_10, "34.999 -> TIER_10");
        check(qualifyTier(BigInteger.valueOf(35), BigInteger.ONE) == TierQualification.TIER_35, "35 -> TIER_35");
        check(qualifyTier(BigInteger.valueOf(100), BigInteger.ONE) == TierQualification.TIER_35, "solo 100 -> TIER_35");
        check(qualifyTier(BigInteger.ZERO, BigInteger.ONE) == TierQualification.NONE, "0 -> NONE");

        // Multi-player fixed 100: 35 + 35 + 10 + 10 + 10 = 100 -> at most 2 TIER_35; impossible to have 3x45 (sum=135 != 100)
        List<TierQualification> tiers = List.of(
                qualifyTier(BigInteger.valueOf(35), BigInteger.ONE),
                qualifyTier(BigInteger.valueOf(35), BigInteger.ONE),
                qualifyTier(BigInteger.valueOf(10), BigInteger.ONE),
                qualifyTier(BigInteger.valueOf(10), BigInteger.ONE),
                qualifyTier(BigInteger.valueOf(10), BigInteger.ONE));
        check(tiers.stream().filter(t -> t == TierQualification.TIER_35).count() == 2, "max 2 TIER_35");
        check(tiers.stream().filter(t -> t == TierQualification.TIER_10).count() == 3, "3 TIER_10");
    }

    // 2. Real frozen era1-content.json C1 settlement + unbound P3-A fixture backward compat
    private static void testFrozenEra1C1SettlementAndUnboundCompat(Path dir, Path era1Json) throws Exception {
        Files.createDirectories(dir);
        // Load real era1-content.json and compile C1 with frozen content binding
        Path copyJson = dir.resolve("era1-copy.json");
        Files.copy(era1Json, copyJson);
        Era1Models.Era1Manifest manifest = Era1JsonLoader.load(copyJson);
        Era1Models.CompiledEra1Bundle compiled = Era1Compiler.compile(manifest);
        FrozenChapterRules c1Rules = compiled.chapters().get(1).frozenRules();
        check(c1Rules.contentBinding() != null, "Era1 C1 has frozen contentBinding");

        // Mutate the external JSON file AFTER freezing -> MUST NOT affect SeasonLedger settlement!
        Files.writeString(copyJson, "{\"corrupted\":true}", StandardCharsets.UTF_8);

        Path ledgerFile = dir.resolve("season-era1-v1.ledger");
        Path acctFile = dir.resolve(AccountEntitlementLedger.DEFAULT_FILENAME);
        try (var sl = SeasonLedger.createNew(ledgerFile, c1Rules.seasonId(), c1Rules);
             var acct = AccountEntitlementLedger.createNew(acctFile)) {
            // Complete all C1 mandatory goals with 3 players:
            // P1 gets >= 35 (TIER_35), P2 gets >= 10 and < 35 (TIER_10), P3 gets < 10 (NONE)
            int seq = 0;
            for (GoalSpec g : c1Rules.goals()) {
                if (!g.mandatory()) continue;
                UUID who = switch (g.goalId()) {
                    case "c1_patrol_clear", "c1_verify_shelter" -> P1; // 28 + 20 = 48 -> TIER_35
                    case "c1_npc_brief", "c1_npc_debrief" -> P2;       // 15 + 12 = 27 -> TIER_10
                    case "c1_deliver_supplies_bread" -> P3;            // 3 -> NONE (< 10!)
                    default -> P1;                                     // remaining -> P1 (70 total)
                };
                if (g.requiresSideEffectTx()) {
                    var tx = sl.reserveDonationTx("tx-" + (++seq), 1, g.goalId(), who, g.target()).orElseThrow();
                    check(sl.resolveDonationTx(tx.txId(), true), "resolved " + g.goalId());
                } else {
                    check(sl.creditObservation(1, g.goalId(), who, "ev-" + (++seq), g.target()) == g.target(), "credited " + g.goalId());
                }
            }
            check(sl.isChapterCompleted(1), "Era1 C1 completed");

            // Original proportional pool receipt remains separate & AVAILABLE
            check(sl.receiptStatus(1, P1) == ReceiptStatus.AVAILABLE && !sl.receiptItems(1, P1).isEmpty(), "P1 pool receipt intact");

            // P1 -> TIER_35 ONLY (mutually exclusive, does NOT get TIER_10 options!) + guaranteed memento
            var cP1 = sl.choiceReceipt(1, P1).orElseThrow();
            check(cP1.tier() == TierQualification.TIER_35 && cP1.options().containsKey("c1_t35_tpa")
                    && !cP1.options().containsKey("c1_t10_tpa"), "P1 got TIER_35 options only");
            check(cP1.receiptId().equals(c1Rules.seasonId() + ":c1:" + P1 + ":choice"), "stable choice receiptId");
            var mP1 = sl.mementoReceipt(1, P1).orElseThrow();
            check("MEMENTO_CAMP_BANNER".equals(mP1.mementoId()) && mP1.label().contains("营地立足"), "P1 guaranteed memento");

            // P2 -> TIER_10 ONLY + guaranteed memento
            var cP2 = sl.choiceReceipt(1, P2).orElseThrow();
            check(cP2.tier() == TierQualification.TIER_10 && cP2.options().containsKey("c1_t10_tpa")
                    && !cP2.options().containsKey("c1_t35_tpa"), "P2 got TIER_10 options only");
            check(sl.mementoReceipt(1, P2).isPresent(), "P2 guaranteed memento");

            // P3 (score 3 < 10) -> NO tier choice and NO memento
            check(sl.choiceReceipt(1, P3).isEmpty() && sl.mementoReceipt(1, P3).isEmpty(), "P3 (<10) gets neither choice nor memento");

            // C1 tier35 choices are deduplicated from guaranteed memento (c1_t35_builder replaces old c1_t35_banner)
            check(cP1.options().containsKey("c1_t35_builder") && !cP1.options().containsKey("c1_t35_banner"),
                    "C1 tier35 choices do not duplicate guaranteed memento");
            check(cP1.options().values().stream().noneMatch(m -> m.containsKey("MEMENTO_CAMP_BANNER")),
                    "no tier35 choice contains MEMENTO_CAMP_BANNER");

            // Claiming TPA_COOLDOWN_COUPON choice succeeds & grants 2 TPA coupons into AccountEntitlementLedger!
            var coord = new TypedRewardCoordinator(sl, acct, noopGateway(true));
            var tpaRes = coord.claimChapterChoice(1, P1, "c1_t35_tpa");
            check(tpaRes.code() == ChoiceClaimCode.COMPLETED && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 2L,
                    "P1 claimed c1_t35_tpa -> 2 TPA_COOLDOWN_COUPON granted");
            // Repeat claim refused
            check(coord.claimChapterChoice(1, P1, "c1_t35_tpa").code() == ChoiceClaimCode.NOT_AVAILABLE, "repeat choice claim refused");
        }

        // Unbound P3-A synthetic fixture (contentBinding == null) -> zero fabricated choices/mementos
        Path unboundFile = dir.resolve("unbound-v1.ledger");
        FrozenChapterRules unboundC1 = FrozenChapterRules.freeze("season-unbound", 1, 1, 0, List.of(),
                List.of(new GoalSpec("g1", 1, true, "visit", 1, 100)), Map.of("IRON_INGOT", 8));
        try (var sl = SeasonLedger.createNew(unboundFile, "season-unbound", unboundC1)) {
            sl.creditObservation(1, "g1", P1, "u-1", 1);
            check(sl.isChapterCompleted(1) && sl.receiptStatus(1, P1) == ReceiptStatus.AVAILABLE, "unbound pool ok");
            check(sl.choiceReceipt(1, P1).isEmpty() && sl.mementoReceipt(1, P1).isEmpty(), "unbound creates ZERO fabricated choices");
        }
    }

    // 3. Mixed material+coupon choice, partial failure, locked choice cold reload, idempotent grant recovery
    private static void testMixedMaterialCouponPartialFailureAndIdempotentRecovery(Path dir) throws Exception {
        Files.createDirectories(dir);
        String mixedJson = """
                {
                  "rewardDefinition": {
                    "tier10Choices": [
                      {"choiceId": "c1_mix_10", "tierMinScore": 10, "rewards": {"IRON_INGOT": 8, "TPA_COOLDOWN_COUPON": 2}},
                      {"choiceId": "c1_alt_10", "tierMinScore": 10, "rewards": {"BREAD": 16}}
                    ],
                    "tier35Choices": [
                      {"choiceId": "c1_mix_35", "tierMinScore": 35, "rewards": {"IRON_INGOT": 12, "TPA_COOLDOWN_COUPON": 3}},
                      {"choiceId": "c1_alt_35", "tierMinScore": 35, "rewards": {"BREAD": 32}}
                    ],
                    "guaranteedMementoId": "MEMENTO_MIX_TEST",
                    "guaranteedMementoLabel": "测试徽章",
                    "oneTierChoiceOnly": true
                  }
                }
                """;
        FrozenChapterRules c1 = FrozenChapterRules.freeze("season-mix", 1, 1, 0, List.of(),
                List.of(new GoalSpec("g_mix", 1, true, "visit", 10, 100)), Map.of("COAL", 10))
                .withContentBindingUtf8("mix-v1", "p3-c1-test", mixedJson);

        Path slFile = dir.resolve("season-mix-v1.ledger");
        Path acctFile = dir.resolve("account-mix-v1.ledger");
        int[] materialDeliverCalls = {0};

        // Case A: Mixed choice where entitlement child SUCCEEDS and material child FAILS -> cold reload -> retry only runs material!
        try (var sl = SeasonLedger.createNew(slFile, "season-mix", c1);
             var acct = AccountEntitlementLedger.createNew(acctFile)) {
            sl.creditObservation(1, "g_mix", P1, "m1", 8); // 80 -> TIER_35
            sl.creditObservation(1, "g_mix", P2, "m2", 2); // 20 -> TIER_10
            check(sl.isChapterCompleted(1), "mixed C1 completed");

            var coordFailMat = new TypedRewardCoordinator(sl, acct, new DeliveryGateway() {
                @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
                @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return false; }
                @Override public void savePlayerData(UUID player) {}
            });
            var r = coordFailMat.claimChapterChoice(1, P1, "c1_mix_35");
            check(r.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT
                    && r.entitlementStatus() == ChildEffectStatus.DONE
                    && r.materialStatus() == ChildEffectStatus.PENDING,
                    "entitlement child DONE while material child visibly PENDING");
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 3L, "3 TPA coupons durably granted");

            // MaterialReconcileVerdict.UNKNOWN MUST keep IN_FLIGHT (never auto-reopen uncertain material delivery!)
            var unk = coordFailMat.reconcileInFlightChoice(1, P1, MaterialReconcileVerdict.UNKNOWN);
            check(unk.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT
                    && sl.choiceReceipt(1, P1).orElseThrow().status() == ReceiptStatus.IN_FLIGHT,
                    "UNKNOWN verdict keeps parent IN_FLIGHT");

            // Explicit NOT_DELIVERED reopens parent to AVAILABLE while preserving locked choice & DONE entitlement child
            coordFailMat.reconcileInFlightChoice(1, P1, MaterialReconcileVerdict.NOT_DELIVERED);
            check(sl.choiceReceipt(1, P1).orElseThrow().status() == ReceiptStatus.AVAILABLE,
                    "explicit NOT_DELIVERED reopens parent to AVAILABLE");
        }

        // Cold reload BOTH ledgers -> choice permanently locked; retry executes ONLY material child, zero double TPA grant!
        try (var sl = SeasonLedger.openExisting(slFile, "season-mix");
             var acct = AccountEntitlementLedger.openExisting(acctFile)) {
            var coordOk = new TypedRewardCoordinator(sl, acct, new DeliveryGateway() {
                @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
                @Override public boolean deliverItems(UUID player, Map<String, Integer> items) {
                    materialDeliverCalls[0]++;
                    return true;
                }
                @Override public void savePlayerData(UUID player) {}
            });
            // Switching choice MUST be refused after cold reload!
            check(coordOk.claimChapterChoice(1, P1, "c1_alt_35").code() == ChoiceClaimCode.INVALID_OR_LOCKED_CHOICE,
                    "cannot switch locked choice after cold reload");
            // Retrying locked choice completes material child ONLY; TPA balance stays 3 (NOT 6)!
            var retry = coordOk.claimChapterChoice(1, P1, "c1_mix_35");
            check(retry.code() == ChoiceClaimCode.COMPLETED && materialDeliverCalls[0] == 1, "retry completed material child");
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 3L, "TPA coupons NOT double-granted on retry");

            // Case B: Account grant succeeds, but SeasonLedger finalize FAILS with disk fault -> cold reload -> idempotent readback reconcile!
            int[] slWrites = {0};
            sl.setFaultHook((pt, p) -> {
                if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    slWrites[0]++;
                    if (slWrites[0] == 2) throw new IOException("SIM_SL_FINALIZE_CRASH");
                }
            });
            var crashRes = coordOk.claimChapterChoice(1, P2, "c1_mix_10");
            check(crashRes.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, "SeasonLedger crash leaves IN_FLIGHT");
            check(acct.balance(P2, EntitlementKind.TPA_COOLDOWN_COUPON) == 2L, "P2 account grant already durable");
        }

        // Cold reload after SeasonLedger finalize crash -> reconcileInFlightChoice reads back durable grant without re-granting!
        try (var sl = SeasonLedger.openExisting(slFile, "season-mix");
             var acct = AccountEntitlementLedger.openExisting(acctFile)) {
            var recBefore = sl.choiceReceipt(1, P2).orElseThrow();
            check(recBefore.status() == ReceiptStatus.IN_FLIGHT
                    && recBefore.entitlementEffectStatus() == ChildEffectStatus.PENDING,
                    "P2 choice stuck IN_FLIGHT with entStatus=PENDING after crash");
            var coord = new TypedRewardCoordinator(sl, acct, noopGateway(true));
            // UNKNOWN advances entStatus via idempotent readback but keeps IN_FLIGHT because matStatus is still PENDING
            var unk2 = coord.reconcileInFlightChoice(1, P2, MaterialReconcileVerdict.UNKNOWN);
            check(unk2.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT
                    && unk2.entitlementStatus() == ChildEffectStatus.DONE
                    && unk2.materialStatus() == ChildEffectStatus.PENDING
                    && sl.choiceReceipt(1, P2).orElseThrow().status() == ReceiptStatus.IN_FLIGHT,
                    "UNKNOWN advances verified entStatus->DONE while keeping matStatus IN_FLIGHT");
            // Explicit DELIVERED completes matStatus -> DONE and parent DONE
            var recRes = coord.reconcileInFlightChoice(1, P2, MaterialReconcileVerdict.DELIVERED);
            check(recRes.code() == ChoiceClaimCode.COMPLETED, "reconciled to DONE via idempotent account readback + DELIVERED");
            check(acct.balance(P2, EntitlementKind.TPA_COOLDOWN_COUPON) == 2L, "ZERO double-grant on idempotent recovery");
        }
    }

    // 4. AccountEntitlementLedger: cross-season persistence, NO TPA holding cap, reserve/commit/release, faults, own-UUID isolation
    private static void testAccountEntitlementLedgerNoCapConsumeAndFaults(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path acctFile = dir.resolve(AccountEntitlementLedger.DEFAULT_FILENAME);

        try (var acct = AccountEntitlementLedger.createNew(acctFile)) {
            // TPA_COOLDOWN_COUPON has NO holding cap (e.g. 5000 + 5000 across two seasons -> 10,000!)
            var g1 = acct.grantFromVerifiedReceipt("season-2:c1:" + P1 + ":choice:ent", P1,
                    Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 5_000L, EntitlementKind.EXTRA_LAND_CHUNK, 2L));
            check(g1.outcome() == GrantOutcome.APPLIED, "season-2 grant applied");
            // Duplicate receipt idempotent
            var g1Dup = acct.grantFromVerifiedReceipt("season-2:c1:" + P1 + ":choice:ent", P1,
                    Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 5_000L, EntitlementKind.EXTRA_LAND_CHUNK, 2L));
            check(g1Dup.outcome() == GrantOutcome.ALREADY_APPLIED_IDEMPOTENT
                    && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 5_000L, "idempotent dedupe");
            // Conflicting receipt throws
            expectThrows(() -> acct.grantFromVerifiedReceipt("season-2:c1:" + P1 + ":choice:ent", P2,
                    Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 1L)), "conflicting receipt rejected");
            // Season-3 adds another 5,000 -> 10,000 (no holding cap!)
            acct.grantFromVerifiedReceipt("season-3:c1:" + P1 + ":choice:ent", P1,
                    Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 5_000L));
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 10_000L, "TPA coupon has NO holding cap (10,000)");

            // Bad/stub/overflow grants rejected
            expectThrows(() -> acct.grantFromVerifiedReceipt("bad-stub", P1, Map.of(EntitlementKind.MEMENTO_STUB, 1L)), "stub grant rejected");
            expectThrows(() -> acct.grantFromVerifiedReceipt("bad-pet", P1, Map.of(EntitlementKind.PET_STUB, 1L)), "pet stub rejected");
            expectThrows(() -> acct.grantFromVerifiedReceipt("bad-zero", P1, Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 0L)), "zero qty rejected");
            expectThrows(() -> acct.grantFromVerifiedReceipt("bad-ovf", P1, Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, Long.MAX_VALUE)), "long overflow rejected");

            // Permanent unit cannot be consumed
            check(acct.reserveConsume("tx-land", P1, EntitlementKind.EXTRA_LAND_CHUNK, 1L, "tpa").outcome() == ReserveOutcome.NOT_CONSUMABLE,
                    "permanent unit not consumable");

            // Reserve -> Release (cancel/failed arrival consumes 0)
            var r1 = acct.reserveConsume("tpa-tx-1", P1, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, "tpa_cooldown_bypass");
            check(r1.outcome() == ReserveOutcome.RESERVED && acct.available(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 9_999L
                    && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 10_000L, "reserved reduces available only");
            check(acct.releaseConsume("tpa-tx-1", "player_moved"), "released on cancel");
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 10_000L
                    && acct.available(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 10_000L, "release consumes 0");

            // Reserve -> Commit (verified arrival decrements exactly 1; duplicate tx/commit blocked)
            var r2 = acct.reserveConsume("tpa-tx-2", P1, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, "tpa_cooldown_bypass");
            check(r2.outcome() == ReserveOutcome.RESERVED, "r2 reserved");
            check(acct.reserveConsume("tpa-tx-2", P1, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, "tpa_cooldown_bypass")
                    .outcome() == ReserveOutcome.DUPLICATE_TX, "duplicate txId refused");
            check(!acct.commitConsume("tpa-tx-2", false), "unverified commit refused");
            check(acct.commitConsume("tpa-tx-2", true), "verified commit decrements 1");
            check(!acct.commitConsume("tpa-tx-2", true), "repeat commit refused");
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 9_999L, "exact decrement to 9,999");

            // Unclear crash: leave tpa-tx-3 PENDING across cold restart
            var r3 = acct.reserveConsume("tpa-tx-3", P1, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, "tpa_cooldown_bypass");
            check(r3.outcome() == ReserveOutcome.RESERVED, "r3 left PENDING");

            // Own-UUID view isolation: P2 sees ZERO of P1's balances or pending txs
            var v2 = acct.playerView(P2);
            check(v2.totalBalances().isEmpty() && v2.pendingTransactions().isEmpty(), "P2 playerView has zero P1 data");

            // Disk fault before atomic move rolls back memory & enters sticky fault
            byte[] diskBefore = Files.readAllBytes(acctFile);
            acct.setFaultHook((pt, p) -> {
                if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) throw new IOException("SIM_ACCT_DISK_ERR");
            });
            expectThrows(() -> acct.commitConsume("tpa-tx-3", true), "disk error throws");
            check(acct.fault().isPresent() && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 9_999L
                    && acct.consumeTx("tpa-tx-3").orElseThrow().state() == ConsumeTxState.PENDING,
                    "memory rolled back cleanly & sticky fault set");
            check(Arrays.equals(diskBefore, Files.readAllBytes(acctFile)), "disk untouched on fault");
        }

        // Cold restart -> cross-season grant dedupe & PENDING tx intact (no blind retry)
        try (var acct = AccountEntitlementLedger.openExisting(acctFile)) {
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 9_999L, "balance survived restart");
            check(acct.reserved(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 1L
                    && acct.available(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 9_998L, "pending reservation survived restart");
            check(acct.grantFromVerifiedReceipt("season-2:c1:" + P1 + ":choice:ent", P1,
                    Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 5_000L, EntitlementKind.EXTRA_LAND_CHUNK, 2L))
                    .outcome() == GrantOutcome.ALREADY_APPLIED_IDEMPOTENT, "cross-restart dedupe intact");
        }
    }

    // 4b. Root review: AccountEntitlementLedger.openExisting rejects ALL semantic corruptions even with valid SHA-256!
    private static void testAccountLedgerValidChecksumSemanticCorruptionsRejected(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path baseFile = dir.resolve("valid-base.ledger");
        try (var acct = AccountEntitlementLedger.createNew(baseFile)) {
            acct.grantFromVerifiedReceipt("g1", P1, Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 5L));
            acct.reserveConsume("tx1", P1, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, "tpa_use");
            check(acct.currentCanonicalByteSize() > 0 && !acct.isHighWatermarkReached(), "size & watermark telemetry ok");
        }
        String raw = Files.readString(baseFile, StandardCharsets.US_ASCII);
        String validBody = raw.substring(0, raw.lastIndexOf('\n', raw.length() - 2) + 1);

        // 1. Missing res.* key while PENDING tx1 exists (prevents double-reservation bypass!)
        writeAndExpectCorrupt(dir.resolve("c1-missing-res.ledger"),
                validBody.replace("K|res." + P1 + ".TPA_COOLDOWN_COUPON|1\n", ""),
                "missing res.* while PENDING tx exists");

        // 2. Extra mismatched res.* key with wrong value (2 instead of 1)
        writeAndExpectCorrupt(dir.resolve("c2-wrong-res.ledger"),
                validBody.replace("K|res." + P1 + ".TPA_COOLDOWN_COUPON|1", "K|res." + P1 + ".TPA_COOLDOWN_COUPON|2"),
                "mismatched res.* value vs PENDING tx");

        // 3. PENDING tx with non-positive amount=0
        writeAndExpectCorrupt(dir.resolve("c3-zero-tx.ledger"),
                validBody.replace("K|tx.tx1.amount|1", "K|tx.tx1.amount|0"),
                "tx with non-positive amount=0");

        // 4. PENDING tx with non-consumable kind EXTRA_LAND_CHUNK
        writeAndExpectCorrupt(dir.resolve("c4-nonconsumable-tx.ledger"),
                validBody.replace("K|tx.tx1.kind|TPA_COOLDOWN_COUPON", "K|tx.tx1.kind|EXTRA_LAND_CHUNK"),
                "tx with non-consumable kind");

        // 5. Orphan tx field (incomplete tx group)
        writeAndExpectCorrupt(dir.resolve("c5-orphan-tx.ledger"),
                validBody + "K|tx.orphan9.purpose|bad\n",
                "orphan tx field");

        // 6. Unknown / illegal key
        writeAndExpectCorrupt(dir.resolve("c6-unknown-key.ledger"),
                validBody + "K|evil.injected|999\n",
                "unknown/illegal key");

        // 7. Non-canonical uppercase UUID (using hex letters a-f so uppercase differs from canonical lowercase)
        writeAndExpectCorrupt(dir.resolve("c7-upper-uuid.ledger"),
                validBody + "K|grant.gupper.player|AAAAAAAA-0000-4000-8000-00000000000A\nK|grant.gupper.items|TPA_COOLDOWN_COUPON:1\n",
                "non-canonical uppercase UUID");

        // 8. Grant containing unresolved stub MEMENTO_STUB:1
        writeAndExpectCorrupt(dir.resolve("c8-stub-grant.ledger"),
                validBody + "K|grant.gstub.player|" + P2 + "\nK|grant.gstub.items|MEMENTO_STUB:1\n",
                "grant containing unresolved stub kind");

        // 9. Double-entry balance tamper: bal=999 while grants-committed=5
        writeAndExpectCorrupt(dir.resolve("c9-bal-tamper.ledger"),
                validBody.replace("K|bal." + P1 + ".TPA_COOLDOWN_COUPON|5", "K|bal." + P1 + ".TPA_COOLDOWN_COUPON|999"),
                "tampered balance != grants - committed consumes");
    }

    private static void writeAndExpectCorrupt(Path file, String body, String label) throws Exception {
        Files.write(file, DurableCanonicalStore.frameCanonicalBody(body));
        boolean corrupt = false;
        try (var bad = AccountEntitlementLedger.openExisting(file)) {
        } catch (DurableCanonicalStore.StoreException ex) {
            corrupt = ex.reason() == DurableCanonicalStore.Reason.CORRUPT;
        }
        check(corrupt, "expected CORRUPT on valid-checksum bad semantics: " + label);
    }

    // 5. EraRankRewardPlanner: 3/1/1 top-3, deterministic tie-breaking, no fill empty ranks, confirmed era only, no 5th era
    private static void testEraRankRewardPlannerTop3AndDeterministicTies(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path slSolo = dir.resolve("era-solo.ledger");
        Path slTie = dir.resolve("era-tie.ledger");
        Path acctFile = dir.resolve("era-acct.ledger");

        // Solo player completes Era 0 -> must receive ONLY [3] (NOT 5, never fills empty ranks!)
        try (var sl = SeasonLedger.createNew(slSolo, "s-solo", simpleChapter("s-solo", 1));
             var acct = AccountEntitlementLedger.createNew(acctFile)) {
            completeSimple(sl, 1, Map.of(P1, 10), "s");
            for (int ch = 2; ch <= 4; ch++) {
                sl.openChapter(simpleChapter("s-solo", ch));
                completeSimple(sl, ch, Map.of(P1, 10), "s");
            }
            // Before era transition confirmed -> MUST refuse!
            expectThrows(() -> EraRankRewardPlanner.computeImmutableEraPlan(sl, 0), "unconfirmed era rejected");
            sl.requestEraAdvance(P1);
            sl.beginApplyEraAdvance();
            sl.confirmEraAdvance(0, true);

            var soloPlan = EraRankRewardPlanner.computeImmutableEraPlan(sl, 0);
            check(soloPlan.winners().size() == 1 && soloPlan.totalCouponsPlanned() == 3L
                    && soloPlan.winners().get(0).coordCoupons() == 3L, "solo era gets [3] only (no empty rank fill)");
            expectThrows(() -> EraRankRewardPlanner.computeImmutableEraPlan(sl, 4), "5th era (era=4) rejected");
        }

        // 4 players with tie on total score (P2 & P3 both score 100 total, but P2 has 2 active chapters vs P3's 1 active chapter!)
        try (var sl = SeasonLedger.createNew(slTie, "s-tie", simpleChapter("s-tie", 1));
             var acct = AccountEntitlementLedger.openExisting(acctFile)) {
            // C1: P1=100; C2: P3=100; C3: P2=50, P4=50; C4: P2=50, P1=50
            // Totals: P1=150 (2 ch), P2=100 (2 ch), P3=100 (1 ch), P4=50 (1 ch)
            completeSimple(sl, 1, Map.of(P1, 10), "t");
            sl.openChapter(simpleChapter("s-tie", 2));
            completeSimple(sl, 2, Map.of(P3, 10), "t");
            sl.openChapter(simpleChapter("s-tie", 3));
            completeSimple(sl, 3, Map.of(P2, 5, P4, 5), "t");
            sl.openChapter(simpleChapter("s-tie", 4));
            completeSimple(sl, 4, Map.of(P2, 5, P1, 5), "t");

            sl.requestEraAdvance(P1);
            sl.beginApplyEraAdvance();
            sl.confirmEraAdvance(0, true);

            var plan = EraRankRewardPlanner.computeImmutableEraPlan(sl, 0);
            check(plan.winners().size() == 3 && plan.totalCouponsPlanned() == 5L, "top 3 total 5 coupons (3/1/1)");
            check(plan.winners().get(0).player().equals(P1) && plan.winners().get(0).coordCoupons() == 3L, "Rank 1 = P1 (3)");
            check(plan.winners().get(1).player().equals(P2) && plan.winners().get(1).coordCoupons() == 1L, "Rank 2 = P2 via activeChapters tie-break (1)");
            check(plan.winners().get(2).player().equals(P3) && plan.winners().get(2).coordCoupons() == 1L, "Rank 3 = P3 (1)");

            // P3-120: no public arbitrary applyWinnerGrant. Runtime recomputes from the real ledger and
            // applies durable idempotent grants; a second pass (and a cold reopen above) must dedupe.
            EraRankRewardRuntime runtime = new EraRankRewardRuntime(sl, acct);
            var firstReport = runtime.reconcile();
            check(firstReport.errors().isEmpty() && firstReport.applied().size() == 3,
                    "runtime recomputed and applied 3 winners");
            var secondReport = runtime.reconcile();
            check(secondReport.errors().isEmpty() && secondReport.applied().isEmpty()
                    && secondReport.alreadyApplied().size() == 3, "second pass fully idempotent");
            check(acct.balance(P1, EntitlementKind.ERA_COORD_COUPON) == 3L
                    && acct.balance(P2, EntitlementKind.ERA_COORD_COUPON) == 1L
                    && acct.balance(P3, EntitlementKind.ERA_COORD_COUPON) == 1L
                    && acct.balance(P4, EntitlementKind.ERA_COORD_COUPON) == 0L, "exact 3/1/1 balances");
            check(acct.ownAppliedGrants(P1).size() == 1 && acct.ownAppliedGrants(P4).isEmpty(),
                    "own grant history scoped to owner only");
        }
    }

    private static FrozenChapterRules simpleChapter(String seasonId, int ch) {
        int era = (ch - 1) / 4;
        return FrozenChapterRules.freeze(seasonId, 1, ch, era, ch == 1 ? List.of() : List.of(ch - 1),
                List.of(new GoalSpec("g_" + ch, 1, true, "visit", 10, 100)), Map.of("IRON_INGOT", 8));
    }

    private static void completeSimple(SeasonLedger sl, int ch, Map<UUID, Integer> contribs, String tag) {
        int i = 0;
        for (var e : contribs.entrySet()) {
            sl.creditObservation(ch, "g_" + ch, e.getKey(), tag + "-c" + ch + "-" + (++i), e.getValue());
        }
        check(sl.isChapterCompleted(ch), "chapter " + ch + " completed");
    }

    private static DeliveryGateway noopGateway(boolean succeed) {
        return new DeliveryGateway() {
            @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
            @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return succeed; }
            @Override public void savePlayerData(UUID player) {}
        };
    }

    @FunctionalInterface interface ThrowingRunnable { void run() throws Exception; }

    private static void expectThrows(ThrowingRunnable r, String msg) {
        boolean threw = false;
        try { r.run(); } catch (Exception ex) { threw = true; }
        check(threw, "expected exception: " + msg);
    }
}
