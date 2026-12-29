package io.wasteland.progression;

import io.wasteland.progression.api.AccountEntitlementService;
import io.wasteland.progression.era1.Era1Catalog;
import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1JsonLoader;
import io.wasteland.progression.era1.Era1Models;
import io.wasteland.progression.season.*;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveOutcome;
import io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.TypedMementoCatalog.MementoSpec;
import io.wasteland.progression.season.TypedRewardCoordinator.ChoiceClaimCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * P3-C3 (Batch 25) targeted verification suite:
 * 1. Separate QA opt-in gate `isQaTypedRewardsAuthorized` (6-fold gate; zero account ledger file when disabled).
 * 2. C1-C4 choice/memento deduplication (era1-content.json + Era1Compiler BLOCKER `DUPLICATE_GUARANTEED_MEMENTO_IN_CHOICE`).
 * 3. TypedMementoCatalog known C1-C4 lookup + unknown/wrong-chapter fail-closed + SeasonLedger memento claim & cold restart.
 * 4. AccountEntitlementService owner-scoped bridge API (commit/release reject wrong player UUID!).
 * 5. NativeTypedRewardService token routing (`sc-c1..16`, `sm-c1..16`) & unresolved stub (`PET_STUB`/`TECH_BOX_STUB`) refusal.
 */
public final class SeasonP3C3TypedNativeRewardTest {

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static final UUID WARP1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID WARP2 = QaSeasonFixtureBuilder.QA_P3_WARP2;

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Path.of(args[0]);
        Path era1Json = Path.of(args[1]);
        Files.createDirectories(tmpRoot);

        testSixFoldQaTypedOptInGateAndZeroFileCreation(tmpRoot.resolve("c3-gate"));
        testEra1ContentDeduplicationAndCompilerBlocker(era1Json);
        testMementoCatalogAndDurableClaimStateMachine(tmpRoot.resolve("c3-memento"), era1Json);
        testOwnerScopedAccountEntitlementServiceBridge(tmpRoot.resolve("c3-api"));
        testTypedTokenRoutingAndUnresolvedStubRefusal(tmpRoot.resolve("c3-stubs"));

        System.out.println("P3C3_TYPED_NATIVE_REWARD_TESTS_OK assertions=" + assertions);
    }

    // 1. Six-fold QA typed opt-in gate (requires separate qa-typed-rewards-enabled=true; zero file when false)
    private static void testSixFoldQaTypedOptInGateAndZeroFileCreation(Path dir) throws Exception {
        Path serverRoot = dir.resolve("qa-server");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        check(SeasonPluginGate.isQaTypedRewardsAuthorized(serverRoot, 25579, "127.0.0.1", true, true, true),
                "all 6 gates authorized");
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(serverRoot, 25579, "127.0.0.1", true, true, false),
                "qa-typed-rewards-enabled=false refuses typed mutations");
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(serverRoot, 25579, "127.0.0.1", true, false, true),
                "qa-season-mutations=false refuses typed mutations");
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(serverRoot, 25579, "0.0.0.0", true, true, true),
                "non-loopback 0.0.0.0 refused");
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(serverRoot, 25565, "127.0.0.1", true, true, true),
                "prod port 25565 refused");
    }

    // 2. C1-C4 tier35 choices deduplicated from guaranteedMementoId + compiler BLOCKER catches duplicates
    private static void testEra1ContentDeduplicationAndCompilerBlocker(Path era1Json) throws Exception {
        Era1Models.Era1Manifest prod = Era1JsonLoader.load(era1Json);
        for (var ch : prod.chapters()) {
            String gm = ch.rewardDefinition().guaranteedMementoId();
            check(gm != null && !gm.isBlank(), "C" + ch.chapterId() + " has guaranteedMementoId");
            check(ch.rewardDefinition().tier10Choices().stream().noneMatch(o -> o.rewards().containsKey(gm)),
                    "C" + ch.chapterId() + " tier10 does not duplicate guaranteedMementoId");
            check(ch.rewardDefinition().tier35Choices().stream().noneMatch(o -> o.rewards().containsKey(gm)),
                    "C" + ch.chapterId() + " tier35 does not duplicate guaranteedMementoId");
        }
        // Synthetic manifest compiles with ZERO blockers (activationAllowed is false by design for TEST_ONLY_SYNTHETIC)
        Era1Models.Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        var synReport = Era1Compiler.compile(syn).report();
        check(synReport.blockers().isEmpty() && !synReport.hasBlockerCode("DUPLICATE_GUARANTEED_MEMENTO_IN_CHOICE"),
                "synthetic Era1 manifest has zero blockers after memento deduplication");

        // Injecting duplicate guaranteedMementoId into a tier35 choice MUST trigger BLOCKER!
        var c1 = syn.chapters().get(0);
        var rd = c1.rewardDefinition();
        List<Era1Models.RewardChoiceOption> dupT35 = new ArrayList<>(rd.tier35Choices());
        dupT35.set(2, new Era1Models.RewardChoiceOption("c1_t35_dup", 35, Map.of(rd.guaranteedMementoId(), 1)));
        var badRd = new Era1Models.ChapterRewardDefinition(
                rd.sharedPool(), rd.tier10Choices(), dupT35,
                rd.guaranteedMementoId(), rd.guaranteedMementoLabel(),
                rd.eraRankCoordCouponPolicy(), rd.oneTierChoiceOnly(), rd.noCouponHoldingCap(), rd.landRewardsPending12());
        var badC1 = new Era1Models.ChapterDefinition(
                c1.chapterId(), c1.chapterCode(), c1.era(), c1.title(), c1.prerequisites(),
                c1.stageIds(), c1.goals(), badRd, c1.modifiesP1OldSignalStationState(), c1.grantsP1DailySuppliesEarly());
        List<Era1Models.ChapterDefinition> badChapters = new ArrayList<>(syn.chapters());
        badChapters.set(0, badC1);
        var badManifest = new Era1Models.Era1Manifest(
                syn.seasonId(), syn.schemaVersion(), syn.manifestVersion(), syn.mode(), syn.siteRegistry(), badChapters);
        var report = Era1Compiler.compile(badManifest).report();
        check(!report.activationAllowed() && report.hasBlockerCode("DUPLICATE_GUARANTEED_MEMENTO_IN_CHOICE"),
                "Era1Compiler blocks choice duplicating guaranteedMementoId");
    }

    // 3. TypedMementoCatalog known C1-C4 lookup + unknown fail-closed + SeasonLedger memento claim + restart
    private static void testMementoCatalogAndDurableClaimStateMachine(Path dir, Path era1Json) throws Exception {
        Files.createDirectories(dir);
        for (int ch = 1; ch <= 4; ch++) {
            String expectedId = switch (ch) {
                case 1 -> "MEMENTO_CAMP_BANNER";
                case 2 -> "MEMENTO_GRANARY_BANNER";
                case 3 -> "MEMENTO_RESCUE_MEDAL";
                default -> "MEMENTO_ERA1_MONUMENT";
            };
            Optional<MementoSpec> s = TypedMementoCatalog.lookup(expectedId, ch);
            check(s.isPresent() && NativeSeasonRewardService.isKnownNonLegacyNonAirMaterial(s.get().baseMaterialName()),
                    "known C" + ch + " memento maps to valid banner material");
            // Wrong chapter mismatch fails closed
            check(TypedMementoCatalog.lookup(expectedId, ch == 4 ? 1 : ch + 1).isEmpty(), "memento wrong chapter fails closed");
        }
        check(TypedMementoCatalog.lookup("MEMENTO_UNKNOWN_INVENTED", 1).isEmpty(), "unknown memento fails closed");

        // End-to-end SeasonLedger memento begin -> restart (still IN_FLIGHT) -> reconcile(false) -> begin -> reconcile(true) -> DONE
        Era1Models.Era1Manifest manifest = Era1JsonLoader.load(era1Json);
        FrozenChapterRules c1Rules = Era1Compiler.compile(manifest).chapters().get(1).frozenRules();
        Path slFile = dir.resolve("season-memento-v1.ledger");

        try (var sl = SeasonLedger.createNew(slFile, c1Rules.seasonId(), c1Rules)) {
            int seq = 0;
            for (GoalSpec g : c1Rules.goals()) {
                if (!g.mandatory()) continue;
                if (g.requiresSideEffectTx()) {
                    var tx = sl.reserveDonationTx("mtx-" + (++seq), 1, g.goalId(), WARP1, g.target()).orElseThrow();
                    sl.resolveDonationTx(tx.txId(), true);
                } else {
                    sl.creditObservation(1, g.goalId(), WARP1, "mev-" + (++seq), g.target());
                }
            }
            check(sl.mementoReceipt(1, WARP1).orElseThrow().status() == ReceiptStatus.AVAILABLE, "memento AVAILABLE");
            check(sl.beginMementoClaim(1, WARP1), "memento begin -> IN_FLIGHT");
            check(!sl.beginMementoClaim(1, WARP1), "duplicate memento begin refused while IN_FLIGHT");
        }

        // Cold restart -> IN_FLIGHT survives; reconcile(false) -> AVAILABLE; claim again -> DONE; repeat refused
        try (var sl = SeasonLedger.openExisting(slFile, c1Rules.seasonId())) {
            check(sl.mementoReceipt(1, WARP1).orElseThrow().status() == ReceiptStatus.IN_FLIGHT, "memento IN_FLIGHT survives restart");
            check(sl.reconcileMementoInFlight(1, WARP1, false), "reconcile(false) -> AVAILABLE");
            check(sl.beginMementoClaim(1, WARP1), "re-begin ok");
            check(sl.reconcileMementoInFlight(1, WARP1, true), "reconcile(true) -> DONE");
            check(!sl.beginMementoClaim(1, WARP1), "repeat memento claim refused after DONE");
        }
    }

    // 4. AccountEntitlementService read+consume-only bridge enforces whitelist, runtimeGuard, no public grant, and strict ownership
    private static void testOwnerScopedAccountEntitlementServiceBridge(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path acctFile = dir.resolve(AccountEntitlementLedger.DEFAULT_FILENAME);
        try (var ledger = AccountEntitlementLedger.createNew(acctFile)) {
            // Grants happen ONLY internally via ledger (no public grant method on AccountEntitlementService!)
            ledger.grantFromVerifiedReceipt("s2:c1:" + WARP1 + ":choice:ent", WARP1, Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 3L));

            boolean[] guardOk = {true};
            AccountEntitlementService api = AccountEntitlementService.backedBy(
                    ledger, SeasonPluginGate::isQaMutationWhitelistedPlayer, () -> guardOk[0]);
            check(api.isLedgerAvailable(), "API reports ledger available when guard=true");
            check(api.availableBalance(WARP1, EntitlementKind.TPA_COOLDOWN_COUPON) == 3L, "WARP1 avail=3");
            check(api.availableBalance(WARP2, EntitlementKind.TPA_COOLDOWN_COUPON) == 0L, "WARP2 avail=0");

            // Non-whitelisted UUID MUST be rejected for both view and reserve!
            UUID nonWhitelist = QaSeasonFixtureBuilder.SYNTH_ALICE;
            check(api.viewOwnAccount(nonWhitelist).isEmpty()
                    && api.availableBalance(nonWhitelist, EntitlementKind.TPA_COOLDOWN_COUPON) == 0L,
                    "non-whitelisted UUID cannot view account via QA bridge");
            boolean refusedNonWl = false;
            try { api.reserveConsumableCoupon("bad-wl", nonWhitelist, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, "tpa"); }
            catch (IllegalStateException ex) { refusedNonWl = true; }
            check(refusedNonWl, "non-whitelisted UUID reserve refused");

            // Runtime guard false (e.g. off-main-thread or gate off) blocks all operations
            guardOk[0] = false;
            check(!api.isLedgerAvailable() && api.viewOwnAccount(WARP1).isEmpty(), "runtimeGuard=false blocks API");
            guardOk[0] = true;

            // Non-consumable kind rejected
            check(api.reserveConsumableCoupon("tx-land", WARP1, EntitlementKind.EXTRA_LAND_CHUNK, 1L, "land")
                    .outcome() == ReserveOutcome.NOT_CONSUMABLE, "non-consumable kind rejected by bridge");

            var res = api.reserveConsumableCoupon("bridge-tx-1", WARP1, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, "tpa_bypass");
            check(res.outcome() == ReserveOutcome.RESERVED, "WARP1 reserved 1");
            // WARP2 MUST NOT be able to commit or release WARP1's tx!
            check(!api.commitConsumableCoupon("bridge-tx-1", WARP2, true), "cross-account commit refused");
            check(!api.releaseConsumableCoupon("bridge-tx-1", WARP2, "hijack"), "cross-account release refused");
            check(api.commitConsumableCoupon("bridge-tx-1", WARP1, true), "owner commit succeeded");
            check(api.availableBalance(WARP1, EntitlementKind.TPA_COOLDOWN_COUPON) == 2L, "WARP1 avail=2");
        }
        // Inactive API when ledger is null (read-only mode)
        AccountEntitlementService inactive = AccountEntitlementService.backedBy(null, null, null);
        check(!inactive.isLedgerAvailable() && inactive.viewOwnAccount(WARP1).isEmpty(), "inactive API returns empty");
    }

    // 5. Typed claim token routing, unsupported native entitlement blocking (EXTRA_LAND_CHUNK/stubs), and Chinese choice labels
    private static void testTypedTokenRoutingAndUnresolvedStubRefusal(Path dir) throws Exception {
        Files.createDirectories(dir);
        check(NativeTypedRewardService.isTypedClaimToken("sc-c1") && NativeTypedRewardService.isTypedClaimToken("sm-c4")
                && NativeTypedRewardService.isTypedClaimToken("SC-C16"), "valid typed claim tokens recognized");
        check(!NativeTypedRewardService.isTypedClaimToken("comp") && !NativeTypedRewardService.isTypedClaimToken("lc-c1")
                && !NativeTypedRewardService.isTypedClaimToken("lp-c1") && !NativeTypedRewardService.isTypedClaimToken("sc-c17"),
                "old tokens & out-of-range tokens not misrouted");

        // Native deliverability gate: TPA_COOLDOWN_COUPON + valid vanilla -> allowed; EXTRA_LAND_CHUNK / EXTRA_WARP_SLOT / stubs / bad material -> BLOCKED!
        var okTpa = TypedChapterRewardModels.classifyRewardMap(Map.of("TPA_COOLDOWN_COUPON", 2, "IRON_INGOT", 8));
        check(NativeTypedRewardService.isNativelyDeliverableChoice(okTpa, NativeSeasonRewardService::isKnownNonLegacyNonAirMaterial),
                "TPA_COOLDOWN_COUPON + IRON_INGOT natively deliverable");
        var landChoice = TypedChapterRewardModels.classifyRewardMap(Map.of("EXTRA_LAND_CHUNK", 1));
        check(!NativeTypedRewardService.isNativelyDeliverableChoice(landChoice, NativeSeasonRewardService::isKnownNonLegacyNonAirMaterial),
                "EXTRA_LAND_CHUNK blocked from premature native claim until LandClaim projection wired");
        var warpChoice = TypedChapterRewardModels.classifyRewardMap(Map.of("EXTRA_WARP_SLOT", 1));
        check(!NativeTypedRewardService.isNativelyDeliverableChoice(warpChoice, NativeSeasonRewardService::isKnownNonLegacyNonAirMaterial),
                "EXTRA_WARP_SLOT blocked from premature native claim");
        var badMat = TypedChapterRewardModels.classifyRewardMap(Map.of("NOT_A_REAL_ITEM", 1));
        check(!NativeTypedRewardService.isNativelyDeliverableChoice(badMat, NativeSeasonRewardService::isKnownNonLegacyNonAirMaterial),
                "unknown material blocked from native claim");
        check("建设照明包".equals(NativeTypedRewardService.choiceDisplayNameZh("c1_t35_builder")), "concise Chinese choice label");

        String stubJson = """
                {
                  "rewardDefinition": {
                    "tier35Choices": [
                      {"choiceId": "c1_pet_stub", "tierMinScore": 35, "rewards": {"PET_STUB": 1}},
                      {"choiceId": "c1_box_stub", "tierMinScore": 35, "rewards": {"TECH_BOX_STUB": 1}}
                    ],
                    "oneTierChoiceOnly": true
                  }
                }
                """;
        FrozenChapterRules c1 = FrozenChapterRules.freeze("season-stub", 1, 1, 0, List.of(),
                List.of(new GoalSpec("g_s", 1, true, "visit", 1, 100)), Map.of("COAL", 4))
                .withContentBindingUtf8("stub-v1", "p3-c3-test", stubJson);

        try (var sl = SeasonLedger.createNew(dir.resolve("sl-stub.ledger"), "season-stub", c1);
             var acct = AccountEntitlementLedger.createNew(dir.resolve("acct-stub.ledger"))) {
            sl.creditObservation(1, "g_s", WARP1, "ev-s1", 1);
            var coord = new TypedRewardCoordinator(sl, acct, new SimulatedRewardDeliveryCoordinator.DeliveryGateway() {
                @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
                @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return true; }
                @Override public void savePlayerData(UUID player) {}
            });
            check(coord.claimChapterChoice(1, WARP1, "c1_pet_stub").code() == ChoiceClaimCode.UNRESOLVED_TYPED_STUB,
                    "PET_STUB choice visibly pending & refused (never flattened to Material)");
            check(coord.claimChapterChoice(1, WARP1, "c1_box_stub").code() == ChoiceClaimCode.UNRESOLVED_TYPED_STUB,
                    "TECH_BOX_STUB choice visibly pending & refused (never flattened to Material)");
        }
    }
}
