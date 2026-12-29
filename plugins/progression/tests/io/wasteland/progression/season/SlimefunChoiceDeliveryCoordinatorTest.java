package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonLedger.SlimefunChoiceContext;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.DeliveryGateway;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.ClaimCode;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.ClaimOutcome;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.NativePackageGateway;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PackageResult;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.Preparation;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PreparedPlan;
import io.wasteland.progression.season.TypedChapterRewardModels.ChildEffectStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenChoiceOption;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenSlimefunChoice;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedChoiceReceipt;
import io.wasteland.progression.season.TypedChapterRewardModels.TierQualification;
import io.wasteland.progression.season.TypedRewardCoordinator.ChoiceClaimCode;
import io.wasteland.progression.season.TypedRewardCoordinator.MaterialReconcileVerdict;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.RewardLine;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.SettlementContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure fixture/contract tests for {@link SlimefunChoiceDeliveryCoordinator}. No Bukkit, Slimefun
 * runtime, command, inventory or formal approval is touched. The catalog/approval below are
 * explicitly QA_ONLY synthetic test objects for isolated ledgers; they are not the formal pool.
 */
public final class SlimefunChoiceDeliveryCoordinatorTest {
    private static final String SEASON = "season-sf75";
    private static final String APPROVAL_ID = "QA_ONLY_TEST_APPROVAL_NOT_FORMAL_T75";
    private static final UUID P1 = UUID.fromString("11111111-0000-4000-8000-000000000075");
    private static final UUID P2 = UUID.fromString("22222222-0000-4000-8000-000000000075");
    private static final UUID P3 = UUID.fromString("33333333-0000-4000-8000-000000000075");
    private static final UUID P4 = UUID.fromString("44444444-0000-4000-8000-000000000075");
    private static final UUID P_OTHER = UUID.fromString("99999999-0000-4000-8000-000000000075");
    private static final String RECEIPT_SUFFIX = ":choice";

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void checkOutcome(ClaimOutcome out, ClaimCode expected, String msg) {
        assertions++;
        if (out.code() != expected) {
            throw new AssertionError("ASSERTION FAILED: " + msg + " expected " + expected
                    + " got " + out.code() + " detail=" + out.detail());
        }
    }

    private static void expectIAE(Runnable action, String fragment, String msg) {
        try {
            action.run();
        } catch (IllegalArgumentException ex) {
            check(ex.getMessage() != null && ex.getMessage().contains(fragment),
                    msg + " expected fragment '" + fragment + "' but got '" + ex.getMessage() + "'");
            return;
        } catch (Throwable ex) {
            check(false, msg + " wrong exception type: " + ex);
            return;
        }
        check(false, msg + " expected IllegalArgumentException");
    }

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Path.of(args.length > 0 ? args[0] : "build/test-tmp/p3-sf-choice-75");
        Files.createDirectories(tmpRoot);

        testNormalMixedAndPureSfDelivery(tmpRoot.resolve("normal"));
        testLegacyOptionsNotTakenOver(tmpRoot.resolve("legacy"));
        testPreflightFailureNoLockNoReserve(tmpRoot.resolve("preflight"));
        testWrongTierPlayerVersionFakeProbeRejected(tmpRoot.resolve("wrong"));
        testGatewayNotSavedKeepsInFlightColdStartNoRepeat(tmpRoot.resolve("not-saved"));
        testNotDeliveredReopenAndExplicitDelivered(tmpRoot.resolve("reopen"));
        testLedgerFaultsAndReadbackFailClosed(tmpRoot.resolve("faults"));
        testReentryAndSingleUsePlan(tmpRoot.resolve("reentry"));

        System.out.println("SLIMFUN_CHOICE_DELIVERY_COORDINATOR_TESTS_OK assertions=" + assertions);
    }

    // ------------------------------------------------------------------
    // Synthetic QA_ONLY frozen chapter/content fixtures (not formal pool/approval)
    // ------------------------------------------------------------------

    private static String line(String kind, String id, int qty) {
        return "{\"kind\": \"" + kind + "\", \"id\": \"" + id + "\", \"qty\": " + qty + "}";
    }

    private static String lines(String... entries) {
        return String.join(", ", entries);
    }

    private static String slimefunChoice(String choiceId, String linesJson) {
        return """
                {
                  "schema": "p3-sf-choice-freeze/v1",
                  "approvedBy": "ROOT",
                  "settlementEra": 0,
                  "slimefunVersion": "4.1.86",
                  "binding": {"seasonId": "season-sf75", "chapterId": 1, "choiceId": "%s", "receiptKind": "PERSONAL_CHOICE"},
                  "catalog": {"sourceVersion": "QA_ONLY_SYNTHETIC_CATALOG_T75", "entries": [
                    {"id": "BANDAGE", "minEra": 0},
                    {"id": "ELECTRIC_MOTOR", "minEra": 0},
                    {"id": "PORTABLE_CRAFTER", "minEra": 0}
                  ]},
                  "approval": {"approvalId": "QA_ONLY_TEST_APPROVAL_NOT_FORMAL_T75", "entries": [
                    {"id": "BANDAGE", "safetyApproved": true, "researchMappingVerified": true, "researchKind": "NO_RESEARCH", "researchKey": null, "researchId": null, "noResearchApproved": true},
                    {"id": "ELECTRIC_MOTOR", "safetyApproved": true, "researchMappingVerified": true, "researchKind": "HAS_RESEARCH", "researchKey": "slimefun:electric_motor", "researchId": 102, "noResearchApproved": false},
                    {"id": "PORTABLE_CRAFTER", "safetyApproved": true, "researchMappingVerified": true, "researchKind": "HAS_RESEARCH", "researchKey": "slimefun:portable_crafter", "researchId": 101, "noResearchApproved": false}
                  ]},
                  "lines": [%s]
                }
                """.formatted(choiceId, linesJson);
    }

    private static String choice(String choiceId, int tier, String rewardsJson, String sfSpecOrNull) {
        return "{\"choiceId\": \"" + choiceId + "\", \"tierMinScore\": " + tier + ", \"rewards\": " + rewardsJson
                + (sfSpecOrNull == null ? "" : ", \"slimefunChoice\": " + sfSpecOrNull) + "}";
    }

    private static String frozenJson(String tier10Choices, String tier35Choices) {
        return """
                {
                  "seasonId": "season-sf75",
                  "chapterId": 1,
                  "era": 0,
                  "rewardDefinition": {
                    "tier10Choices": [ %s ],
                    "tier35Choices": [ %s ],
                    "guaranteedMementoId": "MEMENTO_SF75_TEST",
                    "guaranteedMementoLabel": "测试徽章",
                    "oneTierChoiceOnly": true
                  }
                }
                """.formatted(tier10Choices, tier35Choices);
    }

    private static String singleSfFrozenJson(String sfChoiceJson) {
        String vanilla10 = choice("c1_t10_vanilla", 10, "{\"BREAD\": 16}", null);
        String vanilla35 = choice("c1_t35_vanilla", 35, "{\"BREAD\": 32}", null);
        return frozenJson(sfChoiceJson + ", " + vanilla10, vanilla35);
    }

    private static String baseFrozenJson() {
        String t10Mix = choice("c1_t10_sf_mix", 10, "{\"IRON_INGOT\": 8, \"PORTABLE_CRAFTER\": 1}",
                slimefunChoice("c1_t10_sf_mix", lines(
                        line("SLIMEFUN_ITEM", "PORTABLE_CRAFTER", 1),
                        line("VANILLA_MATERIAL", "IRON_INGOT", 8))));
        String t10Only = choice("c1_t10_sf_only", 10, "{\"BANDAGE\": 6}",
                slimefunChoice("c1_t10_sf_only", lines(line("SLIMEFUN_ITEM", "BANDAGE", 6))));
        String t10Vanilla = choice("c1_t10_vanilla", 10, "{\"BREAD\": 16}", null);
        String t35Mix = choice("c1_t35_sf_mix", 35, "{\"ELECTRIC_MOTOR\": 2, \"IRON_INGOT\": 12, \"PORTABLE_CRAFTER\": 1}",
                slimefunChoice("c1_t35_sf_mix", lines(
                        line("SLIMEFUN_ITEM", "ELECTRIC_MOTOR", 2),
                        line("SLIMEFUN_ITEM", "PORTABLE_CRAFTER", 1),
                        line("VANILLA_MATERIAL", "IRON_INGOT", 12))));
        String t35Only = choice("c1_t35_sf_only", 35, "{\"BANDAGE\": 4}",
                slimefunChoice("c1_t35_sf_only", lines(line("SLIMEFUN_ITEM", "BANDAGE", 4))));
        String t35Vanilla = choice("c1_t35_vanilla", 35, "{\"BREAD\": 32}", null);
        return frozenJson(String.join(", ", t10Mix, t10Only, t10Vanilla),
                String.join(", ", t35Mix, t35Only, t35Vanilla));
    }

    private static String legacyFrozenJson() {
        String mix = choice("c1_old_mix", 10, "{\"IRON_INGOT\": 8, \"TPA_COOLDOWN_COUPON\": 2}", null);
        String vanilla = choice("c1_old_vanilla", 10, "{\"BREAD\": 16}", null);
        String t35 = choice("c1_old_35", 35, "{\"IRON_INGOT\": 12, \"TPA_COOLDOWN_COUPON\": 3}", null);
        return frozenJson(String.join(", ", mix, vanilla), t35);
    }

    private static String legacyUnfrozenRawJson() {
        String raw = choice("c1_t10_raw_unfrozen", 10, "{\"PORTABLE_CRAFTER\": 1}", null);
        String vanilla10 = choice("c1_t10_vanilla", 10, "{\"BREAD\": 16}", null);
        String t35 = choice("c1_t35_vanilla", 35, "{\"BREAD\": 32}", null);
        return frozenJson(raw + ", " + vanilla10, t35);
    }

    private static String replaceAll(String source, String target, String replacement) {
        check(source.contains(target), "fixture substring present (replaceAll): " + target);
        return source.replace(target, replacement);
    }

    private static FrozenChapterRules rulesFor(String frozenJson) {
        return FrozenChapterRules.freeze(SEASON, 1, 1, 0, List.of(),
                        List.of(new GoalSpec("g_sf75", 1, true, "visit", 10, 100)), Map.of("COAL", 10))
                .withContentBindingUtf8("sf75-test-v1", "p3-sf75-test", frozenJson);
    }

    private static Path setupLedger(Path dir, String frozenJson, String ledgerName) throws Exception {
        Files.createDirectories(dir);
        FrozenChapterRules c1 = rulesFor(frozenJson);
        Path ledgerFile = dir.resolve(ledgerName);
        try (SeasonLedger sl = SeasonLedger.createNew(ledgerFile, SEASON, c1)) {
            check(sl.creditObservation(1, "g_sf75", P1, "sf75-e1", 5) == 5, "P1 credit accepted");
            check(sl.creditObservation(1, "g_sf75", P2, "sf75-e2", 1) == 1, "P2 credit accepted");
            check(sl.creditObservation(1, "g_sf75", P4, "sf75-e4", 3) == 3, "P4 credit accepted");
            check(sl.creditObservation(1, "g_sf75", P3, "sf75-e3", 1) == 1, "P3 credit accepted (completes)");
            check(sl.isChapterCompleted(1), "synthetic chapter 1 settled");
        }
        return ledgerFile;
    }

    private static SlimefunFrozenChoiceEvidence expectedEvidence(
            String frozenJson, int chapterId, TierQualification tier, UUID player, String choiceId) {
        var spec = TypedChapterRewardModels.parseFrozenRewardSpec(frozenJson)
                .orElseThrow(() -> new AssertionError("fixture rewardDefinition missing"));
        FrozenChoiceOption option = null;
        for (FrozenChoiceOption o : spec.optionsForTier(tier)) {
            if (o.choiceId().equals(choiceId)) option = o;
        }
        check(option != null && option.slimefunChoice() != null, "fixture SF option present: " + choiceId);
        FrozenSlimefunChoice sf = option.slimefunChoice();
        return SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(sf.catalog(), sf.approval(), sf.settlement(),
                SEASON, chapterId, player, SEASON + ":c" + chapterId + ":" + player + RECEIPT_SUFFIX,
                choiceId, sf.lines());
    }

    private static FrozenSlimefunChoice sfSpecFor(String frozenJson, TierQualification tier, String choiceId) {
        var spec = TypedChapterRewardModels.parseFrozenRewardSpec(frozenJson)
                .orElseThrow(() -> new AssertionError("fixture rewardDefinition missing"));
        for (FrozenChoiceOption o : spec.optionsForTier(tier)) {
            if (o.choiceId().equals(choiceId) && o.slimefunChoice() != null) return o.slimefunChoice();
        }
        throw new AssertionError("fixture SF option missing: " + choiceId);
    }

    private static DeliveryGateway legacyGateway(int[] calls, boolean space) {
        return new DeliveryGateway() {
            @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return space; }
            @Override public boolean deliverItems(UUID player, Map<String, Integer> items) {
                calls[0]++;
                return true;
            }
            @Override public void savePlayerData(UUID player) { calls[0]++; }
        };
    }

    private static TreeMap<String, String> readKv(Path ledgerFile) throws Exception {
        String body = DurableCanonicalStore.readBodyReadOnly(ledgerFile);
        return CanonicalKV.decode(SeasonLedger.HEADER, body);
    }

    // ------------------------------------------------------------------
    // Fake pure-Java gateway contract implementation (no Bukkit/inventory)
    // ------------------------------------------------------------------

    private enum PrepareMode { OK, NOT_PREPARED, THROW, FORGED_CONTEXT, NULL_PLAN, NULL_CONTEXT }
    private enum CommitMode { SAVED, NOT_WRITTEN, UNCERTAIN, UNCERTAIN_AFTER_WRITE, THROW }

    private static final class FakePlan implements PreparedPlan {
        final SlimefunChoiceContext context;
        final String evidenceCode;
        boolean used;
        FakePlan(SlimefunChoiceContext context) {
            this.context = context;
            this.evidenceCode = context.evidence().encode();
        }
    }

    private static final class FakeGateway implements NativePackageGateway {
        PrepareMode prepareMode = PrepareMode.OK;
        CommitMode commitMode = CommitMode.SAVED;
        String prepareDetail = "SIM_PREFLIGHT_REFUSED";
        Runnable onPrepare;
        Runnable onCommit;
        int prepareCalls;
        int commitCalls;
        int inventoryWrites;
        int writeAttempts;
        SlimefunChoiceContext lastPreparedContext;
        SlimefunChoiceContext lastCommitContext;
        FakePlan lastPlan;
        boolean snapshotMatches = true;

        @Override public Preparation prepare(SlimefunChoiceContext realContext) {
            prepareCalls++;
            lastPreparedContext = realContext;
            if (onPrepare != null) onPrepare.run();
            return switch (prepareMode) {
                case THROW -> throw new IllegalStateException("SIM_PREPARE_THROW");
                case NOT_PREPARED -> Preparation.notPrepared(prepareDetail);
                case NULL_PLAN -> new Preparation(true, null, realContext, "missing temporary plan");
                case NULL_CONTEXT -> new Preparation(true, new FakePlan(realContext), null, "missing context");
                case FORGED_CONTEXT -> new Preparation(true, new FakePlan(realContext),
                        forgeOtherPlayerContext(realContext), "forged probe context");
                case OK -> new Preparation(true, new FakePlan(realContext), realContext, "prepared");
            };
        }

        @Override public PackageResult commitOnce(PreparedPlan plan, SlimefunChoiceContext reservedContext) {
            commitCalls++;
            lastCommitContext = reservedContext;
            if (onCommit != null) onCommit.run();
            if (commitMode == CommitMode.THROW) throw new IllegalStateException("SIM_COMMIT_THROW");
            if (!(plan instanceof FakePlan fp)) return PackageResult.UNCERTAIN;
            lastPlan = fp;
            if (fp.used) return PackageResult.UNCERTAIN;
            fp.used = true;
            if (!snapshotMatches || !reservedContext.equals(fp.context)
                    || !fp.evidenceCode.equals(reservedContext.evidence().encode())) {
                return PackageResult.NOT_WRITTEN;
            }
            switch (commitMode) {
                case NOT_WRITTEN: return PackageResult.NOT_WRITTEN;
                case UNCERTAIN: return PackageResult.UNCERTAIN;
                case UNCERTAIN_AFTER_WRITE:
                    writeAttempts++;
                    return PackageResult.UNCERTAIN;
                case SAVED:
                    writeAttempts++;
                    inventoryWrites++;
                    return PackageResult.SAVED;
                default:
                    return PackageResult.UNCERTAIN;
            }
        }
    }

    private static SlimefunChoiceContext forgeOtherPlayerContext(SlimefunChoiceContext real) {
        List<RewardLine> lines = new ArrayList<>();
        for (var l : real.evidence().lines()) {
            lines.add(new RewardLine(l.kind(), l.id(), l.quantity()));
        }
        String forgedReceipt = SEASON + ":c" + real.chapterId() + ":" + P_OTHER + RECEIPT_SUFFIX;
        SlimefunFrozenChoiceEvidence forgedEvidence = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                real.catalog(), real.approval(), real.settlement(),
                real.evidence().seasonId(), real.chapterId(), P_OTHER,
                forgedReceipt, real.choiceId(), lines);
        return new SlimefunChoiceContext(forgedReceipt, real.chapterId(), P_OTHER, real.tier(),
                real.choiceId(), real.settlement(), real.catalog(), real.approval(), forgedEvidence);
    }

    // ------------------------------------------------------------------
    // 1. Normal mixed vanilla+SF and pure SF claims: single gateway execution
    // ------------------------------------------------------------------

    private static void testNormalMixedAndPureSfDelivery(Path dir) throws Exception {
        String json = baseFrozenJson();
        Path ledger = setupLedger(dir, json, "normal.ledger");
        SlimefunFrozenChoiceEvidence mixedExpected =
                expectedEvidence(json, 1, TierQualification.TIER_35, P1, "c1_t35_sf_mix");
        SlimefunFrozenChoiceEvidence pureExpected =
                expectedEvidence(json, 1, TierQualification.TIER_10, P2, "c1_t10_sf_only");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            String bodyBefore = DurableCanonicalStore.readBodyReadOnly(ledger);
            var previewOpt = coord.previewChoice(1, P1, "c1_t35_sf_mix");
            check(previewOpt.isPresent(), "preview mixed present");
            SlimefunChoiceContext pctx = previewOpt.get();
            check(pctx.receiptId().equals(SEASON + ":c1:" + P1 + ":choice")
                    && pctx.choiceId().equals("c1_t35_sf_mix")
                    && pctx.player().equals(P1) && pctx.chapterId() == 1
                    && pctx.catalog().entries().size() == 3 && pctx.approval().entries().size() == 3
                    && pctx.approval().approvalId().equals(APPROVAL_ID)
                    && pctx.settlement().slimefunVersion().equals("4.1.86")
                    && pctx.evidence().equals(mixedExpected) && pctx.evidence().lines().size() == 3,
                    "preview exposes full real catalog/approval/evidence/option/receipt");
            check(DurableCanonicalStore.readBodyReadOnly(ledger).equals(bodyBefore),
                    "preview writes nothing");
            var recBefore = sl.choiceReceipt(1, P1).orElseThrow();
            check(recBefore.status() == ReceiptStatus.AVAILABLE && recBefore.lockedChoiceId() == null
                    && recBefore.slimefunEvidence().isEmpty(), "preview grants/locks nothing");
            check(coord.previewChoice(1, P1, "c1_t10_vanilla").isEmpty()
                    && coord.previewChoice(1, P1, "c1_t10_sf_only").isEmpty()
                    && coord.previewChoice(1, P2, "c1_t35_sf_mix").isEmpty()
                    && coord.previewChoice(1, P2, "c1_t10_sf_only").isPresent(),
                    "preview only for real frozen SF option of that receipt/tier/player");

            FakeGateway gateway = new FakeGateway();
            ClaimOutcome out = coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", gateway);
            checkOutcome(out, ClaimCode.COMPLETED, "mixed SF+vanilla claim completes");
            check(gateway.prepareCalls == 1 && gateway.commitCalls == 1
                    && gateway.writeAttempts == 1 && gateway.inventoryWrites == 1,
                    "mixed claim single prepare + single full-package commit/write");
            check(gateway.lastPreparedContext != null
                    && gateway.lastPreparedContext.equals(gateway.lastCommitContext)
                    && gateway.lastPreparedContext.evidence().equals(mixedExpected)
                    && gateway.lastPreparedContext.catalog().entries().size() == 3
                    && gateway.lastPreparedContext.approval().entries().size() == 3
                    && gateway.lastPreparedContext.choiceId().equals("c1_t35_sf_mix")
                    && gateway.lastPreparedContext.receiptId().equals(SEASON + ":c1:" + P1 + ":choice"),
                    "gateway prepare/commit received same real full context and evidence");
            check(gateway.lastPlan != null && gateway.lastPlan.used
                    && gateway.lastPlan.context.evidence().equals(mixedExpected),
                    "same single-use temporary plan handed to commit once");
            var p1Done = sl.choiceReceipt(1, P1).orElseThrow();
            check(p1Done.status() == ReceiptStatus.DONE && p1Done.lockedChoiceId().equals("c1_t35_sf_mix")
                    && p1Done.materialEffectStatus() == ChildEffectStatus.DONE
                    && p1Done.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && p1Done.slimefunEvidence().orElseThrow().equals(mixedExpected),
                    "mixed receipt ends DONE/mat DONE/ent NONE with exact evidence");
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", gateway),
                    ClaimCode.NOT_AVAILABLE, "DONE repeat rejected");
            check(gateway.prepareCalls == 1 && gateway.commitCalls == 1 && gateway.writeAttempts == 1,
                    "DONE repeat never re-enters gateway");
            check(coord.previewChoice(1, P1, "c1_t35_sf_mix").isEmpty(), "DONE preview empty");

            FakeGateway pureGateway = new FakeGateway();
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", pureGateway),
                    ClaimCode.COMPLETED, "pure SF claim completes");
            check(pureGateway.prepareCalls == 1 && pureGateway.commitCalls == 1 && pureGateway.inventoryWrites == 1
                    && pureGateway.lastPreparedContext.evidence().equals(pureExpected)
                    && pureGateway.lastPreparedContext.evidence().lines().stream()
                            .allMatch(l -> l.kind() == LineKind.SLIMEFUN_ITEM),
                    "pure SF claim uses exact single-kind evidence/context");
            var p2Done = sl.choiceReceipt(1, P2).orElseThrow();
            check(p2Done.status() == ReceiptStatus.DONE
                    && p2Done.materialEffectStatus() == ChildEffectStatus.DONE
                    && p2Done.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && p2Done.slimefunEvidence().orElseThrow().equals(pureExpected),
                    "pure SF receipt DONE exact evidence");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledger, SEASON)) {
            var p1 = reopened.choiceReceipt(1, P1).orElseThrow();
            var p2 = reopened.choiceReceipt(1, P2).orElseThrow();
            check(p1.status() == ReceiptStatus.DONE && p1.materialEffectStatus() == ChildEffectStatus.DONE
                    && p1.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && p1.slimefunEvidence().orElseThrow().equals(mixedExpected),
                    "mixed cold reopen DONE strict");
            check(p2.status() == ReceiptStatus.DONE && p2.slimefunEvidence().orElseThrow().equals(pureExpected),
                    "pure SF cold reopen DONE strict");
            var coord = new SlimefunChoiceDeliveryCoordinator(reopened);
            FakeGateway g = new FakeGateway();
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g),
                    ClaimCode.NOT_AVAILABLE, "cold DONE repeat rejected");
            check(g.prepareCalls == 0 && g.commitCalls == 0 && g.writeAttempts == 0,
                    "cold DONE repeat zero gateway");
        }
    }

    // ------------------------------------------------------------------
    // 2. Pure legacy vanilla / old TPA / unfrozen raw option not taken over
    // ------------------------------------------------------------------

    private static void testLegacyOptionsNotTakenOver(Path dir) throws Exception {
        Path ledger = setupLedger(dir.resolve("sf"), baseFrozenJson(), "legacy-vanilla.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeGateway sfGateway = new FakeGateway();
            String bodyBefore = DurableCanonicalStore.readBodyReadOnly(ledger);
            checkOutcome(coord.claimSlimefunChoice(1, P3, "c1_t10_vanilla", sfGateway),
                    ClaimCode.NOT_SLIMEFUN_OPTION, "legacy vanilla option rejected by SF coordinator");
            check(sfGateway.prepareCalls == 0 && sfGateway.commitCalls == 0
                    && DurableCanonicalStore.readBodyReadOnly(ledger).equals(bodyBefore),
                    "legacy vanilla not touched by SF gateway/ledger");
            var rec = sl.choiceReceipt(1, P3).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty(),
                    "legacy vanilla receipt unchanged by SF path");
            check(coord.previewChoice(1, P3, "c1_t10_vanilla").isEmpty(),
                    "legacy vanilla has no SF preview");

            int[] calls = {0};
            try (AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(dir.resolve("sf-acct.ledger"))) {
                var oldCoord = new TypedRewardCoordinator(sl, acct, legacyGateway(calls, true));
                var oldOut = oldCoord.claimChapterChoice(1, P3, "c1_t10_vanilla");
                check(oldOut.code() == ChoiceClaimCode.COMPLETED && calls[0] > 0,
                        "old coordinator still completes legacy vanilla option");
                var done = sl.choiceReceipt(1, P3).orElseThrow();
                check(done.status() == ReceiptStatus.DONE && done.lockedChoiceId().equals("c1_t10_vanilla")
                        && done.materialEffectStatus() == ChildEffectStatus.DONE
                        && done.entitlementEffectStatus() == ChildEffectStatus.NONE
                        && done.slimefunEvidence().isEmpty(),
                        "legacy vanilla DONE receipt has no SF evidence");
            }
            check(!sl.beginSlimefunChoiceClaim(1, P3, "c1_t10_vanilla"),
                    "SF reservation path refuses legacy vanilla option");
        }

        Path oldLedger = setupLedger(dir.resolve("old"), legacyFrozenJson(), "legacy-tpa.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(oldLedger, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeGateway g = new FakeGateway();
            String bodyBefore = DurableCanonicalStore.readBodyReadOnly(oldLedger);
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_old_35", g),
                    ClaimCode.NOT_SLIMEFUN_OPTION, "old TPA mixed option rejected by SF coordinator");
            check(g.prepareCalls == 0 && g.commitCalls == 0
                    && DurableCanonicalStore.readBodyReadOnly(oldLedger).equals(bodyBefore),
                    "old TPA option not touched by SF gateway/ledger");
            var rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty(),
                    "old TPA receipt unchanged by SF path");
            int[] calls = {0};
            try (AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(dir.resolve("old-acct.ledger"))) {
                var oldCoord = new TypedRewardCoordinator(sl, acct, legacyGateway(calls, true));
                var out = oldCoord.claimChapterChoice(1, P1, "c1_old_35");
                check(out.code() == ChoiceClaimCode.COMPLETED && calls[0] > 0,
                        "old TPA+vanilla option unchanged via existing path");
                var done = sl.choiceReceipt(1, P1).orElseThrow();
                check(done.status() == ReceiptStatus.DONE
                        && done.materialEffectStatus() == ChildEffectStatus.DONE
                        && done.entitlementEffectStatus() == ChildEffectStatus.DONE
                        && done.slimefunEvidence().isEmpty(),
                        "old TPA DONE receipt has no SF evidence");
            }
        }

        Path rawLedger = setupLedger(dir.resolve("raw"), legacyUnfrozenRawJson(), "legacy-raw.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(rawLedger, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeGateway g = new FakeGateway();
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_raw_unfrozen", g),
                    ClaimCode.NOT_SLIMEFUN_OPTION, "unfrozen SF-looking raw option rejected by SF coordinator");
            check(g.prepareCalls == 0 && g.commitCalls == 0
                    && coord.previewChoice(1, P2, "c1_t10_raw_unfrozen").isEmpty(),
                    "unfrozen option has no preview/gateway");
            var rec = sl.choiceReceipt(1, P2).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty(),
                    "unfrozen option not locked");
            check(!sl.beginSlimefunChoiceClaim(1, P2, "c1_t10_raw_unfrozen"),
                    "SF reservation path refuses unfrozen raw option");
        }
    }

    // ------------------------------------------------------------------
    // 3. Failed preflight (space/eligibility/throw/null plan) reserves nothing
    // ------------------------------------------------------------------

    private static void testPreflightFailureNoLockNoReserve(Path dir) throws Exception {
        String json = baseFrozenJson();
        Path ledger = setupLedger(dir, json, "preflight.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            String bodyBefore = DurableCanonicalStore.readBodyReadOnly(ledger);

            FakeGateway insufficient = new FakeGateway();
            insufficient.prepareMode = PrepareMode.NOT_PREPARED;
            insufficient.prepareDetail = "INSUFFICIENT_INVENTORY";
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", insufficient),
                    ClaimCode.PREFLIGHT_FAILED, "insufficient package inventory fails precheck");
            check(insufficient.prepareCalls == 1 && insufficient.commitCalls == 0
                    && insufficient.writeAttempts == 0,
                    "insufficient space: prepare once, zero commit/write");
            check(DurableCanonicalStore.readBodyReadOnly(ledger).equals(bodyBefore),
                    "insufficient space leaves ledger bytes unchanged");
            var rec = sl.choiceReceipt(1, P2).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.materialEffectStatus() == ChildEffectStatus.NONE
                    && rec.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && rec.slimefunEvidence().isEmpty(),
                    "insufficient space leaves receipt unlocked/no evidence/no reservation");

            FakeGateway unknown = new FakeGateway();
            unknown.prepareMode = PrepareMode.NOT_PREPARED;
            unknown.prepareDetail = "UNKNOWN_ELIGIBILITY_OR_RESEARCH_NOT_LOADED";
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", unknown),
                    ClaimCode.PREFLIGHT_FAILED, "unknown eligibility/research fails precheck");
            check(unknown.prepareCalls == 1 && unknown.commitCalls == 0 && unknown.writeAttempts == 0,
                    "unknown eligibility: zero commit/write");

            FakeGateway throwing = new FakeGateway();
            throwing.prepareMode = PrepareMode.THROW;
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", throwing),
                    ClaimCode.PREFLIGHT_FAILED, "throwing prepare treated as preflight failure");
            check(throwing.prepareCalls == 1 && throwing.commitCalls == 0 && throwing.writeAttempts == 0,
                    "throwing prepare: zero commit/write");

            FakeGateway nullPlan = new FakeGateway();
            nullPlan.prepareMode = PrepareMode.NULL_PLAN;
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", nullPlan),
                    ClaimCode.PREFLIGHT_FAILED, "prepared without temporary plan rejected");
            check(nullPlan.prepareCalls == 1 && nullPlan.commitCalls == 0 && nullPlan.writeAttempts == 0,
                    "missing plan: zero commit/write");

            check(DurableCanonicalStore.readBodyReadOnly(ledger).equals(bodyBefore),
                    "all failed preflights leave ledger bytes unchanged");
            var still = sl.choiceReceipt(1, P2).orElseThrow();
            check(still.status() == ReceiptStatus.AVAILABLE && still.lockedChoiceId() == null
                    && still.slimefunEvidence().isEmpty(),
                    "all failed preflights leave receipt unlocked without evidence");
            check(coord.previewChoice(1, P2, "c1_t10_sf_only").isPresent(),
                    "preview still read-only available after failed preflights");

            FakeGateway ok = new FakeGateway();
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", ok),
                    ClaimCode.COMPLETED, "same receipt can still claim after failed preflights");
            check(ok.prepareCalls == 1 && ok.commitCalls == 1 && ok.inventoryWrites == 1,
                    "successful retry uses one prepare/one commit");
        }
    }

    // ------------------------------------------------------------------
    // 4. Wrong tier / other player / wrong version / fake probe rejected
    // ------------------------------------------------------------------

    private static void testWrongTierPlayerVersionFakeProbeRejected(Path dir) throws Exception {
        String json = baseFrozenJson();
        Path ledger = setupLedger(dir.resolve("a"), json, "wrong.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeGateway g = new FakeGateway();
            String body = DurableCanonicalStore.readBodyReadOnly(ledger);
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t10_sf_only", g),
                    ClaimCode.INVALID_OR_LOCKED_CHOICE, "tier35 player selecting tier10 option rejected");
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t35_sf_mix", g),
                    ClaimCode.INVALID_OR_LOCKED_CHOICE, "tier10 player selecting tier35 option rejected");
            checkOutcome(coord.claimSlimefunChoice(1, P3, "c1_t35_sf_mix", g),
                    ClaimCode.INVALID_OR_LOCKED_CHOICE, "other tier10 player cannot use tier35 option");
            checkOutcome(coord.claimSlimefunChoice(1, P_OTHER, "c1_t35_sf_mix", g),
                    ClaimCode.NOT_FOUND, "unrelated player has no receipt");
            checkOutcome(coord.claimSlimefunChoice(1, P1, "does_not_exist", g),
                    ClaimCode.INVALID_OR_LOCKED_CHOICE, "unknown choice rejected");
            check(g.prepareCalls == 0 && g.commitCalls == 0 && g.writeAttempts == 0,
                    "wrong tier/player/choice never enter gateway");
            check(DurableCanonicalStore.readBodyReadOnly(ledger).equals(body),
                    "wrong tier/player rejections leave ledger unchanged");

            FakeGateway forged = new FakeGateway();
            forged.prepareMode = PrepareMode.FORGED_CONTEXT;
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", forged),
                    ClaimCode.PREFLIGHT_FAILED, "fake probe with forged other-player context rejected");
            check(forged.prepareCalls == 1 && forged.commitCalls == 0 && forged.writeAttempts == 0,
                    "forged probe: zero commit/write");
            var rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty(),
                    "forged probe does not reserve/lock/write evidence");
            check(DurableCanonicalStore.readBodyReadOnly(ledger).equals(body),
                    "forged probe leaves ledger bytes unchanged");

            FakeGateway nullCtx = new FakeGateway();
            nullCtx.prepareMode = PrepareMode.NULL_CONTEXT;
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", nullCtx),
                    ClaimCode.PREFLIGHT_FAILED, "prepared without context rejected");
            check(nullCtx.prepareCalls == 1 && nullCtx.commitCalls == 0 && nullCtx.writeAttempts == 0,
                    "null context: zero commit/write");
        }

        String validSingle = singleSfFrozenJson(choice("c1_t10_sf_only", 10, "{\"BANDAGE\": 6}",
                slimefunChoice("c1_t10_sf_only", lines(line("SLIMEFUN_ITEM", "BANDAGE", 6)))));
        FrozenSlimefunChoice sf = sfSpecFor(validSingle, TierQualification.TIER_10, "c1_t10_sf_only");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                        sf.catalog(), sf.approval(), new SettlementContext(0, "4.1.87"),
                        SEASON, 1, P2, SEASON + ":c1:" + P2 + RECEIPT_SUFFIX, "c1_t10_sf_only", sf.lines()),
                "VERSION_MISMATCH", "evidence construction refuses wrong runtime version");

        for (String badVersion : List.of("4.1.87", "Legacy4.1.86")) {
            String badJson = replaceAll(validSingle, "\"4.1.86\"", "\"" + badVersion + "\"");
            Path badDir = dir.resolve("ver-" + badVersion.replace('.', '_'));
            Files.createDirectories(badDir);
            Path badLedger = badDir.resolve("wrong-version.ledger");
            try (SeasonLedger sl = SeasonLedger.createNew(badLedger, SEASON, rulesFor(badJson))) {
                String bodyBefore = DurableCanonicalStore.readBodyReadOnly(badLedger);
                expectIAE(() -> sl.creditObservation(1, "g_sf75", P1, "ver-ev-1", 10),
                        "version must be", "wrong frozen SF version aborts settlement: " + badVersion);
                check(!sl.isChapterCompleted(1) && sl.choiceReceipt(1, P1).isEmpty()
                        && DurableCanonicalStore.readBodyReadOnly(badLedger).equals(bodyBefore),
                        "wrong version settlement leaves no receipt/bytes: " + badVersion);
            }
            try (SeasonLedger reopened = SeasonLedger.openExisting(badLedger, SEASON)) {
                var coord = new SlimefunChoiceDeliveryCoordinator(reopened);
                FakeGateway g = new FakeGateway();
                checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t10_sf_only", g),
                        ClaimCode.NOT_FOUND, "wrong version ledger has no claimable SF receipt: " + badVersion);
                check(g.prepareCalls == 0 && g.commitCalls == 0 && g.writeAttempts == 0,
                        "wrong version zero gateway: " + badVersion);
            }
        }
    }

    // ------------------------------------------------------------------
    // 5. NOT_WRITTEN / UNCERTAIN / throw keep IN_FLIGHT, cold start, no retry
    // ------------------------------------------------------------------

    private static void testGatewayNotSavedKeepsInFlightColdStartNoRepeat(Path dir) throws Exception {
        String json = baseFrozenJson();
        Path ledger = setupLedger(dir, json, "not-saved.ledger");
        SlimefunFrozenChoiceEvidence p1Exp =
                expectedEvidence(json, 1, TierQualification.TIER_35, P1, "c1_t35_sf_mix");
        SlimefunFrozenChoiceEvidence p2Exp =
                expectedEvidence(json, 1, TierQualification.TIER_10, P2, "c1_t10_sf_only");
        SlimefunFrozenChoiceEvidence p4Exp =
                expectedEvidence(json, 1, TierQualification.TIER_10, P4, "c1_t10_sf_mix");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);

            FakeGateway notWritten = new FakeGateway();
            notWritten.commitMode = CommitMode.NOT_WRITTEN;
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", notWritten),
                    ClaimCode.NOT_WRITTEN_IN_FLIGHT, "NOT_WRITTEN keeps IN_FLIGHT");
            check(notWritten.prepareCalls == 1 && notWritten.commitCalls == 1
                    && notWritten.writeAttempts == 0 && notWritten.inventoryWrites == 0,
                    "NOT_WRITTEN performs no inventory write");
            var p1 = sl.choiceReceipt(1, P1).orElseThrow();
            check(p1.status() == ReceiptStatus.IN_FLIGHT && p1.lockedChoiceId().equals("c1_t35_sf_mix")
                    && p1.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p1.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && p1.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "NOT_WRITTEN receipt IN_FLIGHT pending with exact evidence");
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", notWritten),
                    ClaimCode.NOT_AVAILABLE, "repeat after NOT_WRITTEN rejected");
            check(notWritten.prepareCalls == 1 && notWritten.commitCalls == 1,
                    "no automatic retry after NOT_WRITTEN");

            FakeGateway uncertainWrite = new FakeGateway();
            uncertainWrite.commitMode = CommitMode.UNCERTAIN_AFTER_WRITE;
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", uncertainWrite),
                    ClaimCode.UNCERTAIN_IN_FLIGHT, "UNCERTAIN after write keeps IN_FLIGHT");
            check(uncertainWrite.prepareCalls == 1 && uncertainWrite.commitCalls == 1
                    && uncertainWrite.writeAttempts == 1 && uncertainWrite.inventoryWrites == 0,
                    "post-write uncertainty attempted one write without SAVED");
            var p2 = sl.choiceReceipt(1, P2).orElseThrow();
            check(p2.status() == ReceiptStatus.IN_FLIGHT && p2.lockedChoiceId().equals("c1_t10_sf_only")
                    && p2.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p2.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && p2.slimefunEvidence().orElseThrow().equals(p2Exp),
                    "uncertain receipt remains IN_FLIGHT/mat PENDING with exact evidence");
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", uncertainWrite),
                    ClaimCode.NOT_AVAILABLE, "repeat after UNCERTAIN rejected");
            check(uncertainWrite.prepareCalls == 1 && uncertainWrite.commitCalls == 1
                    && uncertainWrite.writeAttempts == 1,
                    "no automatic retry after uncertainty");

            FakeGateway throwing = new FakeGateway();
            throwing.commitMode = CommitMode.THROW;
            checkOutcome(coord.claimSlimefunChoice(1, P4, "c1_t10_sf_mix", throwing),
                    ClaimCode.UNCERTAIN_IN_FLIGHT, "gateway commit exception treated as UNCERTAIN");
            check(throwing.prepareCalls == 1 && throwing.commitCalls == 1 && throwing.writeAttempts == 0,
                    "commit exception not retried");
            var p4 = sl.choiceReceipt(1, P4).orElseThrow();
            check(p4.status() == ReceiptStatus.IN_FLIGHT && p4.lockedChoiceId().equals("c1_t10_sf_mix")
                    && p4.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p4.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && p4.slimefunEvidence().orElseThrow().equals(p4Exp),
                    "thrown commit leaves IN_FLIGHT with exact evidence");
            checkOutcome(coord.claimSlimefunChoice(1, P4, "c1_t10_sf_mix", throwing),
                    ClaimCode.NOT_AVAILABLE, "repeat after commit exception rejected");
            check(throwing.prepareCalls == 1 && throwing.commitCalls == 1,
                    "no automatic retry after commit exception");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledger, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(reopened);
            var p1 = reopened.choiceReceipt(1, P1).orElseThrow();
            var p2 = reopened.choiceReceipt(1, P2).orElseThrow();
            var p4 = reopened.choiceReceipt(1, P4).orElseThrow();
            check(p1.status() == ReceiptStatus.IN_FLIGHT && p1.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p1.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && p1.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "cold reopen NOT_WRITTEN receipt IN_FLIGHT strict");
            check(p2.status() == ReceiptStatus.IN_FLIGHT && p2.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p2.slimefunEvidence().orElseThrow().equals(p2Exp),
                    "cold reopen UNCERTAIN receipt IN_FLIGHT strict");
            check(p4.status() == ReceiptStatus.IN_FLIGHT && p4.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p4.slimefunEvidence().orElseThrow().equals(p4Exp),
                    "cold reopen thrown-commit receipt IN_FLIGHT strict");
            FakeGateway g = new FakeGateway();
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g),
                    ClaimCode.NOT_AVAILABLE, "cold IN_FLIGHT repeat rejected (P1)");
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", g),
                    ClaimCode.NOT_AVAILABLE, "cold IN_FLIGHT repeat rejected (P2)");
            checkOutcome(coord.claimSlimefunChoice(1, P4, "c1_t10_sf_mix", g),
                    ClaimCode.NOT_AVAILABLE, "cold IN_FLIGHT repeat rejected (P4)");
            check(g.prepareCalls == 0 && g.commitCalls == 0 && g.writeAttempts == 0,
                    "cold IN_FLIGHT repeats never enter gateway");
        }
    }

    // ------------------------------------------------------------------
    // 6. NOT_DELIVERED locked reopen only same choice; explicit DELIVERED completes
    // ------------------------------------------------------------------

    private static void testNotDeliveredReopenAndExplicitDelivered(Path dir) throws Exception {
        String json = baseFrozenJson();
        Path ledger = setupLedger(dir.resolve("a"), json, "reopen.ledger");
        SlimefunFrozenChoiceEvidence p1Exp =
                expectedEvidence(json, 1, TierQualification.TIER_35, P1, "c1_t35_sf_mix");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(dir.resolve("a-acct.ledger"))) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeGateway fail = new FakeGateway();
            fail.commitMode = CommitMode.UNCERTAIN;
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", fail),
                    ClaimCode.UNCERTAIN_IN_FLIGHT, "initial uncertain claim leaves IN_FLIGHT");
            check(fail.prepareCalls == 1 && fail.commitCalls == 1, "initial single attempt");

            int[] oldCalls = {0};
            var oldCoord = new TypedRewardCoordinator(sl, acct, legacyGateway(oldCalls, true));
            var unknown = oldCoord.reconcileInFlightChoice(1, P1, MaterialReconcileVerdict.UNKNOWN);
            check(unknown.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT && oldCalls[0] == 0,
                    "explicit UNKNOWN keeps IN_FLIGHT without delivery");
            var afterUnknown = sl.choiceReceipt(1, P1).orElseThrow();
            check(afterUnknown.status() == ReceiptStatus.IN_FLIGHT
                    && afterUnknown.lockedChoiceId().equals("c1_t35_sf_mix")
                    && afterUnknown.materialEffectStatus() == ChildEffectStatus.PENDING
                    && afterUnknown.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && afterUnknown.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "UNKNOWN preserves lock/evidence/pending");

            var notDelivered = oldCoord.reconcileInFlightChoice(1, P1, MaterialReconcileVerdict.NOT_DELIVERED);
            check(notDelivered.code() != ChoiceClaimCode.COMPLETED && oldCalls[0] == 0,
                    "explicit NOT_DELIVERED reopens without delivery");
            var reopened = sl.choiceReceipt(1, P1).orElseThrow();
            check(reopened.status() == ReceiptStatus.AVAILABLE
                    && reopened.lockedChoiceId().equals("c1_t35_sf_mix")
                    && reopened.materialEffectStatus() == ChildEffectStatus.PENDING
                    && reopened.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && reopened.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "NOT_DELIVERED keeps lock/evidence/pending");

            FakeGateway otherGateway = new FakeGateway();
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_only", otherGateway),
                    ClaimCode.INVALID_OR_LOCKED_CHOICE,
                    "reopened locked SF receipt refuses other SF choice");
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_vanilla", otherGateway),
                    ClaimCode.INVALID_OR_LOCKED_CHOICE,
                    "reopened locked SF receipt refuses legacy alternative");
            check(coord.previewChoice(1, P1, "c1_t35_sf_only").isEmpty()
                    && coord.previewChoice(1, P1, "c1_t35_sf_mix").isPresent(),
                    "preview after reopen only offers the same locked choice");
            check(!sl.beginChoiceClaim(1, P1, "c1_t35_sf_mix"),
                    "old begin path refuses reopened receipt carrying SF evidence");
            check(!sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_only"),
                    "SF begin path refuses reopened receipt other choice");
            check(otherGateway.prepareCalls == 0 && otherGateway.commitCalls == 0,
                    "other/legacy choices after reopen never enter gateway");

            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", otherGateway),
                    ClaimCode.COMPLETED, "same locked SF choice reclaim succeeds after NOT_DELIVERED");
            check(otherGateway.prepareCalls == 1 && otherGateway.commitCalls == 1
                    && otherGateway.inventoryWrites == 1
                    && otherGateway.lastPreparedContext.evidence().equals(p1Exp)
                    && otherGateway.lastPreparedContext.choiceId().equals("c1_t35_sf_mix"),
                    "reclaim only same locked choice reaches gateway once with unchanged evidence");
            check(oldCalls[0] == 0, "old delivery gateway never invoked for SF path");
            var done = sl.choiceReceipt(1, P1).orElseThrow();
            check(done.status() == ReceiptStatus.DONE && done.lockedChoiceId().equals("c1_t35_sf_mix")
                    && done.materialEffectStatus() == ChildEffectStatus.DONE
                    && done.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && done.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "reclaimed same choice completes DONE with unchanged evidence");
        }

        Path ledger2 = setupLedger(dir.resolve("b"), json, "explicit-delivered.ledger");
        SlimefunFrozenChoiceEvidence p2Exp =
                expectedEvidence(json, 1, TierQualification.TIER_10, P2, "c1_t10_sf_only");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger2, SEASON);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(dir.resolve("b-acct.ledger"))) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeGateway fail = new FakeGateway();
            fail.commitMode = CommitMode.NOT_WRITTEN;
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", fail),
                    ClaimCode.NOT_WRITTEN_IN_FLIGHT, "P2 failure leaves IN_FLIGHT for manual verdict");
            int[] oldCalls = {0};
            var oldCoord = new TypedRewardCoordinator(sl, acct, legacyGateway(oldCalls, true));
            var delivered = oldCoord.reconcileInFlightChoice(1, P2, MaterialReconcileVerdict.DELIVERED);
            check(delivered.code() == ChoiceClaimCode.COMPLETED && oldCalls[0] == 0,
                    "explicit DELIVERED completes without delivery gateway");
            var rec = sl.choiceReceipt(1, P2).orElseThrow();
            check(rec.status() == ReceiptStatus.DONE
                    && rec.materialEffectStatus() == ChildEffectStatus.DONE
                    && rec.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && rec.lockedChoiceId().equals("c1_t10_sf_only")
                    && rec.slimefunEvidence().orElseThrow().equals(p2Exp),
                    "explicit DELIVERED preserves exact evidence");
            FakeGateway repeat = new FakeGateway();
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", repeat),
                    ClaimCode.NOT_AVAILABLE, "after explicit DELIVERED repeat rejected");
            check(repeat.prepareCalls == 0 && repeat.commitCalls == 0 && repeat.writeAttempts == 0,
                    "repeat after DELIVERED zero gateway");
        }
        try (SeasonLedger reopened2 = SeasonLedger.openExisting(ledger2, SEASON)) {
            var rec = reopened2.choiceReceipt(1, P2).orElseThrow();
            check(rec.status() == ReceiptStatus.DONE
                    && rec.slimefunEvidence().orElseThrow().equals(p2Exp),
                    "explicitly DELIVERED cold reopen DONE strict");
        }
    }

    // ------------------------------------------------------------------
    // 7. Sticky faults / reservation faults / confirmation faults fail closed
    // ------------------------------------------------------------------

    private static void testLedgerFaultsAndReadbackFailClosed(Path dir) throws Exception {
        String json = baseFrozenJson();
        SlimefunFrozenChoiceEvidence p1Exp =
                expectedEvidence(json, 1, TierQualification.TIER_35, P1, "c1_t35_sf_mix");

        // a) sticky fault already present before any gateway call
        Path ledgerA = setupLedger(dir.resolve("a"), json, "sticky.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerA, SEASON)) {
            sl.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    throw new IOException("SIM_STICKY_SEED");
                }
            });
            try {
                sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix");
                check(false, "seed write expected StoreFaultException");
            } catch (DurableCanonicalStore.StoreFaultException ex) {
                check(true, "seed write sets sticky fault");
            }
            check(sl.fault().isPresent(), "sticky fault active");
            FakeGateway g = new FakeGateway();
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g),
                    ClaimCode.LEDGER_FAULT, "sticky fault stops claim before gateway");
            check(g.prepareCalls == 0 && g.commitCalls == 0 && g.writeAttempts == 0,
                    "sticky fault zero gateway");
            check(coord.previewChoice(1, P1, "c1_t35_sf_mix").isEmpty(),
                    "sticky fault makes preview fail closed");
            var rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty(),
                    "sticky failure leaves in-memory receipt AVAILABLE/no evidence");
        }
        try (SeasonLedger reopenedA = SeasonLedger.openExisting(ledgerA, SEASON)) {
            var rec = reopenedA.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty(),
                    "cold reopen after pre-move reservation fault is AVAILABLE without partial state");
        }

        // b) fault during coordinator reservation BEFORE_ATOMIC_MOVE
        Path ledgerB = setupLedger(dir.resolve("b"), json, "begin-before.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerB, SEASON)) {
            sl.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    throw new IOException("SIM_BEGIN_BEFORE");
                }
            });
            FakeGateway g = new FakeGateway();
            checkOutcome(new SlimefunChoiceDeliveryCoordinator(sl).claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g),
                    ClaimCode.LEDGER_FAULT, "reservation pre-move fault stops gateway");
            check(g.prepareCalls == 1 && g.commitCalls == 0 && g.writeAttempts == 0
                    && sl.fault().isPresent(),
                    "pre-move reservation fault: prepare only, no commit, sticky fault");
            var rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty(),
                    "in-memory receipt untouched after pre-move reservation fault");
        }
        try (SeasonLedger reopenedB = SeasonLedger.openExisting(ledgerB, SEASON)) {
            var rec = reopenedB.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty(),
                    "cold reopen after pre-move reservation fault stays AVAILABLE/no evidence");
        }

        // c) fault during coordinator reservation AFTER_ATOMIC_MOVE
        Path ledgerC = setupLedger(dir.resolve("c"), json, "begin-after.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerC, SEASON)) {
            sl.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.AFTER_ATOMIC_MOVE_BEFORE_DIR_SYNC) {
                    throw new IOException("SIM_BEGIN_AFTER");
                }
            });
            FakeGateway g = new FakeGateway();
            checkOutcome(new SlimefunChoiceDeliveryCoordinator(sl).claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g),
                    ClaimCode.LEDGER_FAULT, "reservation post-move fault stops gateway");
            check(g.prepareCalls == 1 && g.commitCalls == 0 && g.writeAttempts == 0
                    && sl.fault().isPresent(),
                    "post-move reservation fault: prepare only, no commit/write");
            var inMem = sl.choiceReceipt(1, P1).orElseThrow();
            check(inMem.status() == ReceiptStatus.AVAILABLE && inMem.slimefunEvidence().isEmpty(),
                    "unconfirmed reservation is not reported committed in memory");
        }
        try (SeasonLedger reopenedC = SeasonLedger.openExisting(ledgerC, SEASON)) {
            var rec = reopenedC.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.IN_FLIGHT && rec.lockedChoiceId().equals("c1_t35_sf_mix")
                    && rec.materialEffectStatus() == ChildEffectStatus.PENDING
                    && rec.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && rec.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "cold reopen after reservation post-move fault has complete IN_FLIGHT evidence");
            FakeGateway g = new FakeGateway();
            checkOutcome(new SlimefunChoiceDeliveryCoordinator(reopenedC)
                            .claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g),
                    ClaimCode.NOT_AVAILABLE, "cold IN_FLIGHT after reservation fault repeat rejected");
            check(g.prepareCalls == 0 && g.commitCalls == 0 && g.writeAttempts == 0,
                    "cold IN_FLIGHT repeat after reservation fault zero gateway");
        }

        // d) fault during mark AFTER atomic move -> sticky fault fail-closed this call
        Path ledgerD = setupLedger(dir.resolve("d"), json, "mark-after.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerD, SEASON)) {
            AtomicInteger moves = new AtomicInteger();
            sl.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.AFTER_ATOMIC_MOVE_BEFORE_DIR_SYNC
                        && moves.incrementAndGet() == 2) {
                    throw new IOException("SIM_MARK_AFTER_MOVE");
                }
            });
            FakeGateway g = new FakeGateway();
            ClaimOutcome out = new SlimefunChoiceDeliveryCoordinator(sl)
                    .claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g);
            check(out.code() == ClaimCode.CONFIRM_FAILED_IN_FLIGHT,
                    "mark post-move fault never reports COMPLETED");
            check(g.prepareCalls == 1 && g.commitCalls == 1 && g.inventoryWrites == 1,
                    "gateway saved once before mark fault");
            check(sl.fault().isPresent(), "mark post-move fault is sticky");
            var inMem = sl.choiceReceipt(1, P1).orElseThrow();
            check(inMem.status() == ReceiptStatus.IN_FLIGHT
                    && inMem.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "mark fault leaves in-memory IN_FLIGHT not DONE");
            FakeGateway repeat = new FakeGateway();
            checkOutcome(new SlimefunChoiceDeliveryCoordinator(sl)
                            .claimSlimefunChoice(1, P1, "c1_t35_sf_mix", repeat),
                    ClaimCode.LEDGER_FAULT, "sticky fault stops repeat before gateway");
            check(repeat.prepareCalls == 0 && repeat.commitCalls == 0 && repeat.writeAttempts == 0,
                    "sticky repeat zero gateway");
        }
        try (SeasonLedger reopenedD = SeasonLedger.openExisting(ledgerD, SEASON)) {
            var rec = reopenedD.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.DONE && rec.lockedChoiceId().equals("c1_t35_sf_mix")
                    && rec.materialEffectStatus() == ChildEffectStatus.DONE
                    && rec.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && rec.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "cold reopen after atomic mark write has DONE evidence (manual audit)");
            FakeGateway repeat = new FakeGateway();
            checkOutcome(new SlimefunChoiceDeliveryCoordinator(reopenedD)
                            .claimSlimefunChoice(1, P1, "c1_t35_sf_mix", repeat),
                    ClaimCode.NOT_AVAILABLE, "cold DONE after mark fault repeat rejected");
            check(repeat.prepareCalls == 0 && repeat.commitCalls == 0 && repeat.writeAttempts == 0,
                    "cold DONE repeat zero gateway");
        }

        // e) fault during mark BEFORE write -> stays IN_FLIGHT cold, repeat rejected no gateway
        Path ledgerE = setupLedger(dir.resolve("e"), json, "mark-before.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerE, SEASON)) {
            AtomicInteger writes = new AtomicInteger();
            sl.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.BEFORE_TMP_WRITE
                        && writes.incrementAndGet() == 2) {
                    throw new IOException("SIM_MARK_BEFORE");
                }
            });
            FakeGateway g = new FakeGateway();
            ClaimOutcome out = new SlimefunChoiceDeliveryCoordinator(sl)
                    .claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g);
            check(out.code() == ClaimCode.CONFIRM_FAILED_IN_FLIGHT,
                    "mark pre-write fault yields CONFIRM_FAILED_IN_FLIGHT not COMPLETED");
            check(g.prepareCalls == 1 && g.commitCalls == 1 && g.inventoryWrites == 1,
                    "gateway saved once before mark pre-write fault");
            check(sl.fault().isPresent(), "mark pre-write fault is sticky");
            var rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.IN_FLIGHT
                    && rec.materialEffectStatus() == ChildEffectStatus.PENDING
                    && rec.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && rec.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "mark pre-write fault leaves IN_FLIGHT pending");
        }
        try (SeasonLedger reopenedE = SeasonLedger.openExisting(ledgerE, SEASON)) {
            var rec = reopenedE.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.IN_FLIGHT && rec.lockedChoiceId().equals("c1_t35_sf_mix")
                    && rec.materialEffectStatus() == ChildEffectStatus.PENDING
                    && rec.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && rec.slimefunEvidence().orElseThrow().equals(p1Exp),
                    "cold reopen after mark pre-write fault is IN_FLIGHT strict");
            FakeGateway repeat = new FakeGateway();
            checkOutcome(new SlimefunChoiceDeliveryCoordinator(reopenedE)
                            .claimSlimefunChoice(1, P1, "c1_t35_sf_mix", repeat),
                    ClaimCode.NOT_AVAILABLE, "cold IN_FLIGHT after mark fault repeat rejected");
            check(repeat.prepareCalls == 0 && repeat.commitCalls == 0 && repeat.writeAttempts == 0,
                    "cold IN_FLIGHT repeat after mark fault zero gateway");
        }
    }

    // ------------------------------------------------------------------
    // 8. Re-entry / same-receipt duplicate guard and single-use temporary plan
    // ------------------------------------------------------------------

    private static void testReentryAndSingleUsePlan(Path dir) throws Exception {
        String json = baseFrozenJson();

        Path ledger = setupLedger(dir.resolve("a"), json, "reentry-prepare.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeGateway g = new FakeGateway();
            ClaimOutcome[] inner = new ClaimOutcome[1];
            g.onPrepare = () -> inner[0] = coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g);
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t35_sf_mix", g),
                    ClaimCode.COMPLETED, "outer claim completes despite prepare re-entry attempt");
            check(inner[0] != null && inner[0].code() == ClaimCode.REENTERED,
                    "re-entry during prepare refused as REENTERED");
            check(g.prepareCalls == 1 && g.commitCalls == 1 && g.inventoryWrites == 1,
                    "prepare re-entry does not duplicate prepare/commit/write");
            check(g.lastPlan != null && g.lastPlan.used, "temporary plan used exactly once");
        }

        Path ledger2 = setupLedger(dir.resolve("b"), json, "reentry-commit.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger2, SEASON)) {
            var coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeGateway g = new FakeGateway();
            ClaimOutcome[] inner = new ClaimOutcome[1];
            g.onCommit = () -> inner[0] = coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", new FakeGateway());
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", g),
                    ClaimCode.COMPLETED, "outer claim completes with commit re-entry attempt");
            check(inner[0] != null && inner[0].code() == ClaimCode.REENTERED,
                    "re-entry during commit refused as REENTERED");
            check(g.prepareCalls == 1 && g.commitCalls == 1 && g.inventoryWrites == 1,
                    "commit re-entry does not duplicate gateway execution");
            checkOutcome(coord.claimSlimefunChoice(1, P2, "c1_t10_sf_only", g),
                    ClaimCode.NOT_AVAILABLE, "same receipt duplicate after completion rejected");
            check(g.prepareCalls == 1 && g.commitCalls == 1 && g.inventoryWrites == 1,
                    "duplicate request adds zero gateway calls");
            check(g.lastPlan != null && g.commitOnce(g.lastPlan, g.lastCommitContext) == PackageResult.UNCERTAIN,
                    "temporary plan is single-use and direct reuse cannot report SAVED");
            check(g.inventoryWrites == 1, "reused temporary plan writes nothing");
        }
    }
}
