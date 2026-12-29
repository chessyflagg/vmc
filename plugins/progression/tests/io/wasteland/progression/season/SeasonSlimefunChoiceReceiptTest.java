package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.DeliveryGateway;
import io.wasteland.progression.season.TypedChapterRewardModels.ChildEffectStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenChoiceOption;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenSlimefunChoice;
import io.wasteland.progression.season.TypedChapterRewardModels.TierQualification;
import io.wasteland.progression.season.TypedRewardCoordinator.ChoiceClaimCode;
import io.wasteland.progression.season.TypedRewardCoordinator.MaterialReconcileVerdict;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.CatalogEntry;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.FrozenCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ApprovalEntry;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.FrozenApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ResearchClaim;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.RewardLine;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Pure fixture/contract tests for wiring {@link SlimefunFrozenChoiceEvidence} into the existing
 * {@code choice.c<ch>.<uuid>} SeasonLedger receipt. No Bukkit, no Slimefun runtime, no commands,
 * no inventory delivery and no formal approval artifact is used. The approval/catalog below are
 * explicitly QA_ONLY synthetic test objects; they are not the formal reward pool.
 */
public final class SeasonSlimefunChoiceReceiptTest {
    private static final String SEASON = "season-sf68";
    private static final String APPROVAL_ID = "QA_ONLY_TEST_APPROVAL_NOT_FORMAL_T68";
    private static final UUID P1 = UUID.fromString("11111111-0000-4000-8000-000000000068");
    private static final UUID P2 = UUID.fromString("22222222-0000-4000-8000-000000000068");
    private static final UUID P3 = UUID.fromString("33333333-0000-4000-8000-000000000068");
    private static final UUID P4 = UUID.fromString("44444444-0000-4000-8000-000000000068");
    private static final String RECEIPT_SUFFIX = ":choice";

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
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

    private static void expectStoreFault(Runnable action, String msg) {
        try {
            action.run();
        } catch (DurableCanonicalStore.StoreFaultException ex) {
            check(true, msg);
            return;
        } catch (Throwable ex) {
            check(false, msg + " wrong exception type: " + ex);
            return;
        }
        check(false, msg + " expected StoreFaultException");
    }

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Path.of(args.length > 0 ? args[0] : "build/test-tmp/p3-sf-choice-68");
        Files.createDirectories(tmpRoot);

        testLegacyFrozenJsonAndOldLedgerPath(tmpRoot.resolve("legacy"));
        testFrozenParserStrictAndBackwardCompatible();
        testSettlementAtomicFreezeColdReadBackAndOldPathBlocked(tmpRoot.resolve("sf"));
        testFaultsLeaveNoHalfWrite(tmpRoot.resolve("fault"));
        testColdReadBackCorruptionRejected(tmpRoot.resolve("corrupt"));
        testInFlightLockedPendingUnknownAndConfirm(tmpRoot.resolve("reconcile"));
        testMalformedFrozenFieldAbortsSettlementWithoutHalfWrite(tmpRoot.resolve("bad-freeze"));

        System.out.println("SEASON_SLIMEFUN_CHOICE_RECEIPT_TESTS_OK assertions=" + assertions);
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
                  "binding": {"seasonId": "season-sf68", "chapterId": 1, "choiceId": "%s", "receiptKind": "PERSONAL_CHOICE"},
                  "catalog": {"sourceVersion": "QA_ONLY_SYNTHETIC_CATALOG_T68", "entries": [
                    {"id": "BANDAGE", "minEra": 0},
                    {"id": "ELECTRIC_MOTOR", "minEra": 0},
                    {"id": "PORTABLE_CRAFTER", "minEra": 0}
                  ]},
                  "approval": {"approvalId": "QA_ONLY_TEST_APPROVAL_NOT_FORMAL_T68", "entries": [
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
                  "seasonId": "season-sf68",
                  "chapterId": 1,
                  "era": 0,
                  "rewardDefinition": {
                    "tier10Choices": [ %s ],
                    "tier35Choices": [ %s ],
                    "guaranteedMementoId": "MEMENTO_SF68_TEST",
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

    private static FrozenChapterRules rulesFor(String frozenJson) {
        return FrozenChapterRules.freeze(SEASON, 1, 1, 0, List.of(),
                        List.of(new GoalSpec("g_sf68", 1, true, "visit", 10, 100)), Map.of("COAL", 10))
                .withContentBindingUtf8("sf68-test-v1", "p3-sf68-test", frozenJson);
    }

    private static Path setupLedger(Path dir, String frozenJson, String ledgerName) throws Exception {
        Files.createDirectories(dir);
        FrozenChapterRules c1 = rulesFor(frozenJson);
        Path ledgerFile = dir.resolve(ledgerName);
        try (SeasonLedger sl = SeasonLedger.createNew(ledgerFile, SEASON, c1)) {
            check(sl.creditObservation(1, "g_sf68", P1, "sf68-e1", 5) == 5, "P1 credit accepted");
            check(sl.creditObservation(1, "g_sf68", P2, "sf68-e2", 1) == 1, "P2 credit accepted");
            check(sl.creditObservation(1, "g_sf68", P4, "sf68-e4", 3) == 3, "P4 credit accepted");
            check(sl.creditObservation(1, "g_sf68", P3, "sf68-e3", 1) == 1, "P3 credit accepted (completes)");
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

    private static String replaceOnce(String source, String target, String replacement) {
        int first = source.indexOf(target);
        check(first >= 0, "fixture substring present: " + target);
        check(source.indexOf(target, first + 1) < 0, "fixture substring unique: " + target);
        return source.substring(0, first) + replacement + source.substring(first + target.length());
    }

    private static String replaceAll(String source, String target, String replacement) {
        check(source.contains(target), "fixture substring present (replaceAll): " + target);
        return source.replace(target, replacement);
    }

    // ------------------------------------------------------------------
    // 1. Legacy frozen JSON (no slimefunChoice) & old ledger path unchanged
    // ------------------------------------------------------------------

    private static void testLegacyFrozenJsonAndOldLedgerPath(Path dir) throws Exception {
        String json = legacyFrozenJson();
        var spec = TypedChapterRewardModels.parseFrozenRewardSpec(json).orElseThrow();
        for (FrozenChoiceOption o : spec.tier10Choices()) {
            check(o.slimefunChoice() == null, "legacy option has no SF definition: " + o.choiceId());
        }
        for (FrozenChoiceOption o : spec.tier35Choices()) {
            check(o.slimefunChoice() == null, "legacy option has no SF definition: " + o.choiceId());
        }

        Path ledger = setupLedger(dir, json, "legacy.ledger");
        TreeMap<String, String> kv = readKv(ledger);
        for (String key : kv.keySet()) {
            check(!key.startsWith("choice.c") || !key.endsWith(".sfEvidence"),
                    "legacy settlement writes no sfEvidence field: " + key);
        }

        Path acctFile = dir.resolve("legacy-account.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(acctFile)) {
            var rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.tier() == TierQualification.TIER_35 && rec.status() == ReceiptStatus.AVAILABLE
                    && rec.lockedChoiceId() == null && rec.slimefunEvidence().isEmpty(),
                    "legacy tier35 receipt shape unchanged");
            var coord = new TypedRewardCoordinator(sl, acct, gateway(new int[]{0}, true));
            var result = coord.claimChapterChoice(1, P1, "c1_old_35");
            check(result.code() == ChoiceClaimCode.COMPLETED, "legacy mixed vanilla+entitlement choice still completes");
            var done = sl.choiceReceipt(1, P1).orElseThrow();
            check(done.status() == ReceiptStatus.DONE && done.lockedChoiceId().equals("c1_old_35")
                    && done.materialEffectStatus() == ChildEffectStatus.DONE
                    && done.entitlementEffectStatus() == ChildEffectStatus.DONE
                    && done.slimefunEvidence().isEmpty(), "legacy DONE receipt has no SF evidence");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledger, SEASON)) {
            var rec = reopened.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.DONE && rec.slimefunEvidence().isEmpty(),
                    "legacy ledger cold-reopens strictly with unchanged receipt");
            check(!reopened.beginChoiceClaim(1, P1, "c1_old_35"), "legacy DONE receipt still refuses re-claim");
        }
    }

    // ------------------------------------------------------------------
    // 2. Frozen SF choice field parser: strict + explicit kind/id/qty
    // ------------------------------------------------------------------

    private static void testFrozenParserStrictAndBackwardCompatible() {
        String base = baseFrozenJson();
        var parsed = TypedChapterRewardModels.parseFrozenRewardSpec(base).orElseThrow();
        FrozenChoiceOption opt = parsed.tier35Choices().stream()
                .filter(o -> o.choiceId().equals("c1_t35_sf_mix")).findFirst().orElseThrow();
        check(opt.slimefunChoice() != null, "SF frozen option parsed");
        FrozenSlimefunChoice sf = opt.slimefunChoice();
        check(sf.approvedBy().equals("ROOT") && sf.approval().approvalId().equals(APPROVAL_ID)
                && sf.approval().slimefunVersion().equals("4.1.86")
                && sf.settlement().frozenEra() == 0 && sf.settlement().slimefunVersion().equals("4.1.86"),
                "frozen SF spec binds full approval/version/era");
        check(sf.catalog().entries().size() == 3 && sf.approval().entries().size() == 3,
                "full catalog and approval entries are frozen, not just digests");
        check(sf.binding().seasonId().equals(SEASON) && sf.binding().chapterId() == 1
                && sf.binding().choiceId().equals("c1_t35_sf_mix")
                && sf.binding().receiptKind().equals("PERSONAL_CHOICE"), "binding source frozen");
        check(sf.lines().size() == 3 && sf.lines().get(0).kind() == LineKind.SLIMEFUN_ITEM
                && sf.lines().get(0).id().equals("ELECTRIC_MOTOR") && sf.lines().get(0).quantity() == 2
                && sf.lines().get(1).id().equals("PORTABLE_CRAFTER") && sf.lines().get(1).quantity() == 1
                && sf.lines().get(2).kind() == LineKind.VANILLA_MATERIAL
                && sf.lines().get(2).id().equals("IRON_INGOT") && sf.lines().get(2).quantity() == 12,
                "explicit LineKind + exact ID + qty canonical order");
        check(opt.rewards().equals(Map.of("ELECTRIC_MOTOR", 2, "IRON_INGOT", 12, "PORTABLE_CRAFTER", 1)),
                "option reward projection matches explicit lines");

        FrozenChoiceOption legacyOpt = parsed.tier35Choices().stream()
                .filter(o -> o.choiceId().equals("c1_t35_vanilla")).findFirst().orElseThrow();
        check(legacyOpt.slimefunChoice() == null && legacyOpt.rewards().equals(Map.of("BREAD", 32)),
                "option without slimefunChoice keeps legacy format");

        String mix = slimefunChoice("c1_t10_sf_mix", lines(
                line("SLIMEFUN_ITEM", "PORTABLE_CRAFTER", 1), line("VANILLA_MATERIAL", "IRON_INGOT", 8)));
        String validMixJson = singleSfFrozenJson(choice("c1_t10_sf_mix", 10,
                "{\"IRON_INGOT\": 8, \"PORTABLE_CRAFTER\": 1}", mix));
        check(TypedChapterRewardModels.parseFrozenRewardSpec(validMixJson).isPresent(), "single SF fixture valid");

        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"p3-sf-choice-freeze/v1\"", "\"p3-sf-choice-freeze/v2\"")),
                "unsupported slimefunChoice schema", "unknown SF freeze schema rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"approvedBy\": \"ROOT\"", "\"approvedBy\": \"QA_ONLY\"")),
                "approvedBy", "non-ROOT approval rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"slimefunVersion\": \"4.1.86\"", "\"slimefunVersion\": \"4.1.87\"")),
                "version must be", "wrong SF version rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"slimefunVersion\": \"4.1.86\"", "\"slimefunVersion\": \"Legacy4.1.86\"")),
                "version must be", "Legacy4.1.86 rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"settlementEra\": 0", "\"settlementEra\": 1")),
                "settlement era", "wrong settlement era vs chapter rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"settlementEra\": 0", "\"settlementEra\": 4")),
                "invalid frozen settlement era", "out-of-range settlement era rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"choiceId\": \"c1_t10_sf_mix\", \"receiptKind\"",
                                "\"choiceId\": \"c1_wrong\", \"receiptKind\"")),
                "binding choiceId mismatch", "binding choiceId must match option");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"receiptKind\": \"PERSONAL_CHOICE\"", "\"receiptKind\": \"SHARED_POOL\"")),
                "PERSONAL_CHOICE", "binding must target personal choice receipt");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"chapterId\": 1, \"choiceId\"", "\"chapterId\": 5, \"choiceId\"")),
                "chapter era", "binding chapter/era mismatch rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson,
                                "{\"kind\": \"SLIMEFUN_ITEM\", \"id\": \"PORTABLE_CRAFTER\", \"qty\": 1}",
                                "{\"kind\": \"OTHER_TYPED\", \"id\": \"TPA_COOLDOWN_COUPON\", \"qty\": 1}")),
                "unsupported slimefunChoice line kind", "other typed line rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        singleSfFrozenJson(choice("c1_t10_sf_mix", 10, "{\"TPA_COOLDOWN_COUPON\": 1}",
                                slimefunChoice("c1_t10_sf_mix", lines(
                                        line("SLIMEFUN_ITEM", "PORTABLE_CRAFTER", 1),
                                        line("VANILLA_MATERIAL", "IRON_INGOT", 8)))))),
                "exactly match rewards", "SF + entitlement mix rejected without fallback");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        singleSfFrozenJson(choice("c1_t10_sf_mix", 10, "{\"IRON_INGOT\": 8}",
                                slimefunChoice("c1_t10_sf_mix", lines(
                                        line("SLIMEFUN_ITEM", "IRON_INGOT", 1),
                                        line("VANILLA_MATERIAL", "IRON_INGOT", 8)))))),
                "duplicate/ambiguous raw id", "same raw ID across kinds rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        singleSfFrozenJson(choice("c1_t10_sf_mix", 10, "{\"PORTABLE_CRAFTER\": 2}",
                                slimefunChoice("c1_t10_sf_mix", lines(
                                        line("SLIMEFUN_ITEM", "PORTABLE_CRAFTER", 1),
                                        line("SLIMEFUN_ITEM", "PORTABLE_CRAFTER", 1)))))),
                "duplicate/ambiguous raw id", "duplicate raw ID rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        singleSfFrozenJson(choice("c1_t10_sf_mix", 10, "{\"IRON_INGOT\": 8}",
                                slimefunChoice("c1_t10_sf_mix", lines(line("VANILLA_MATERIAL", "IRON_INGOT", 8)))))),
                "at least one SLIMEFUN_ITEM", "vanilla-only slimefunChoice rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        singleSfFrozenJson(choice("c1_t10_sf_mix", 10, "{\"COPPER_DUST\": 1}",
                                slimefunChoice("c1_t10_sf_mix", lines(line("SLIMEFUN_ITEM", "COPPER_DUST", 1)))))),
                "not in frozen catalog", "SF id absent from frozen catalog rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceAll(validMixJson, "\"safetyApproved\": true", "\"safetyApproved\": false")),
                "not safety approved", "unapproved SF line rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceAll(validMixJson, "\"researchMappingVerified\": true", "\"researchMappingVerified\": false")),
                "research mapping not verified", "unverified research mapping rejected");
        String noResearch = slimefunChoice("c1_t10_sf_only", lines(line("SLIMEFUN_ITEM", "BANDAGE", 6)));
        String noResearchJson = singleSfFrozenJson(choice("c1_t10_sf_only", 10, "{\"BANDAGE\": 6}", noResearch));
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(noResearchJson, "\"noResearchApproved\": true", "\"noResearchApproved\": false")),
                "no-research approval", "NO_RESEARCH without explicit approval rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"lines\": [", "\"extra\": 1, \"lines\": [")),
                "unexpected/missing fields", "unknown slimefunChoice field rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"approvedBy\": \"ROOT\",", "")),
                "unexpected/missing fields", "missing slimefunChoice field rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceOnce(validMixJson, "\"qty\": 1", "\"qty\": 1.0")),
                "canonical non-negative integer", "non-integer qty rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        singleSfFrozenJson("{\"choiceId\": \"c1_t10_sf_mix\", \"tierMinScore\": 10, "
                                + "\"rewards\": {\"PORTABLE_CRAFTER\": 1}, \"slimefunChoice\": []}")),
                "must be an object", "non-object slimefunChoice rejected");
        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(
                        replaceAll(validMixJson, "\"rewards\":", "\"typedCandidates\": [], \"rewards\":")),
                "typedCandidates are not allowed", "legacy typedCandidates field rejected in frozen chapter");
    }

    // ------------------------------------------------------------------
    // 3. Settlement + atomic freeze + strict cold readback + old path blocked
    // ------------------------------------------------------------------

    private static void testSettlementAtomicFreezeColdReadBackAndOldPathBlocked(Path dir) throws Exception {
        String json = baseFrozenJson();
        Path ledger = setupLedger(dir, json, "sf.ledger");
        Path acctFile = dir.resolve("sf-account.ledger");
        SlimefunFrozenChoiceEvidence p1Expected =
                expectedEvidence(json, 1, TierQualification.TIER_35, P1, "c1_t35_sf_mix");
        SlimefunFrozenChoiceEvidence p2Expected =
                expectedEvidence(json, 1, TierQualification.TIER_10, P2, "c1_t10_sf_only");

        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(acctFile)) {
            var p1Before = sl.choiceReceipt(1, P1).orElseThrow();
            check(p1Before.status() == ReceiptStatus.AVAILABLE && p1Before.lockedChoiceId() == null
                    && p1Before.slimefunEvidence().isEmpty(), "settlement creates ordinary AVAILABLE receipt without evidence");

            int[] calls = {0};
            var coord = new TypedRewardCoordinator(sl, acct, gateway(calls, true));
            var oldResult = coord.claimChapterChoice(1, P1, "c1_t35_sf_mix");
            check(oldResult.code() != ChoiceClaimCode.COMPLETED && calls[0] == 0,
                    "old coordinator path refuses mixed SF option and never delivers");
            var p1AfterOld = sl.choiceReceipt(1, P1).orElseThrow();
            check(p1AfterOld.status() == ReceiptStatus.AVAILABLE && p1AfterOld.lockedChoiceId() == null
                    && p1AfterOld.slimefunEvidence().isEmpty(), "failed old path leaves receipt untouched");

            check(!sl.beginChoiceClaim(1, P1, "c1_t35_sf_mix"), "old beginChoiceClaim refuses explicit mixed SF option");
            check(!sl.beginChoiceClaim(1, P2, "c1_t10_sf_only"), "old beginChoiceClaim refuses pure SF option");
            var p2Untouched = sl.choiceReceipt(1, P2).orElseThrow();
            check(p2Untouched.status() == ReceiptStatus.AVAILABLE && p2Untouched.lockedChoiceId() == null
                    && p2Untouched.slimefunEvidence().isEmpty(), "pure SF option not locked by old path");

            // Wrong player/receipt/choice/chapter cannot be reserved.
            check(!sl.beginSlimefunChoiceClaim(1, P1, "c1_t10_sf_mix"), "tier35 player cannot select choice outside settled tier35 options");
            check(!sl.beginSlimefunChoiceClaim(1, P2, "c1_t35_sf_mix"), "tier mismatch choice rejected");
            check(!sl.beginSlimefunChoiceClaim(1, P2, "no_such_choice"), "unknown choice rejected");
            check(!sl.beginSlimefunChoiceClaim(1, P3, "c1_t10_vanilla"), "SF method rejects legacy vanilla option");

            check(sl.beginSlimefunChoiceClaim(1, P2, "c1_t10_sf_only"), "pure SF choice atomic reservation succeeds");
            var p2 = sl.choiceReceipt(1, P2).orElseThrow();
            check(p2.status() == ReceiptStatus.IN_FLIGHT && p2.lockedChoiceId().equals("c1_t10_sf_only")
                    && p2.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p2.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && p2.slimefunEvidence().isPresent() && p2.slimefunEvidence().get().equals(p2Expected),
                    "pure SF reservation atomically writes status/locked/child states/evidence");
            check(p2.slimefunEvidence().get().encode().equals(p2Expected.encode()),
                    "stored SF evidence canonical encoding matches derived evidence");

            check(sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"), "mixed SF+vanilla choice reservation succeeds");
            var p1 = sl.choiceReceipt(1, P1).orElseThrow();
            check(p1.status() == ReceiptStatus.IN_FLIGHT && p1.lockedChoiceId().equals("c1_t35_sf_mix")
                    && p1.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p1.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && p1.slimefunEvidence().isPresent() && p1.slimefunEvidence().get().equals(p1Expected),
                    "mixed SF reservation binds exact frozen lines and evidence");
            check(p1.slimefunEvidence().get().lines().size() == 3
                    && p1.slimefunEvidence().get().lines().get(0).id().equals("ELECTRIC_MOTOR")
                    && p1.slimefunEvidence().get().lines().get(1).id().equals("PORTABLE_CRAFTER")
                    && p1.slimefunEvidence().get().lines().get(2).id().equals("IRON_INGOT"),
                    "mixed evidence has explicit kinds/exact IDs/qty (no Material guessing)");

            // Exclusivity: another choice cannot be reserved over the locked/IN_FLIGHT receipt.
            check(!sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_only"), "second SF choice refused while IN_FLIGHT");
            check(!sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"), "repeat reservation while IN_FLIGHT refused");
            check(!sl.beginChoiceClaim(1, P1, "c1_t35_vanilla"), "old path refuses receipt that already has SF evidence");

            // Legacy vanilla option in the same SF-enabled chapter continues to work via old path.
            check(!sl.beginChoiceClaim(1, P3, "c1_t35_sf_mix"), "wrong tier choice refused");
            var p3Old = coord.claimChapterChoice(1, P3, "c1_t10_vanilla");
            check(p3Old.code() == ChoiceClaimCode.COMPLETED && calls[0] > 0,
                    "vanilla option in SF-enabled chapter still uses old vanilla path");
            var p3 = sl.choiceReceipt(1, P3).orElseThrow();
            check(p3.status() == ReceiptStatus.DONE && p3.lockedChoiceId().equals("c1_t10_vanilla")
                    && p3.slimefunEvidence().isEmpty(), "legacy vanilla receipt unaffected by SF field");
        }

        // Cold restart strict readback: evidence is read from disk, never rebuilt from draft/external files.
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledger, SEASON)) {
            var p1 = reopened.choiceReceipt(1, P1).orElseThrow();
            var p2 = reopened.choiceReceipt(1, P2).orElseThrow();
            check(p1.status() == ReceiptStatus.IN_FLIGHT && p1.lockedChoiceId().equals("c1_t35_sf_mix")
                    && p1.slimefunEvidence().orElseThrow().equals(p1Expected)
                    && p1.slimefunEvidence().orElseThrow().encode().equals(p1Expected.encode()),
                    "cold start preserves exact mixed SF evidence");
            check(p2.status() == ReceiptStatus.IN_FLIGHT && p2.lockedChoiceId().equals("c1_t10_sf_only")
                    && p2.slimefunEvidence().orElseThrow().equals(p2Expected),
                    "cold start preserves exact pure SF evidence");
            check(!reopened.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"),
                    "cold-started IN_FLIGHT receipt refuses automatic re-reservation");
            check(!reopened.beginChoiceClaim(1, P1, "c1_t35_sf_mix"),
                    "cold-started receipt with SF evidence refuses old path");
        }
    }

    // ------------------------------------------------------------------
    // 4. Fault injection: no half-written status/evidence
    // ------------------------------------------------------------------

    private static void testFaultsLeaveNoHalfWrite(Path dir) throws Exception {
        String json = baseFrozenJson();
        SlimefunFrozenChoiceEvidence expected =
                expectedEvidence(json, 1, TierQualification.TIER_35, P1, "c1_t35_sf_mix");

        // A) failure before atomic move: disk + memory both keep the old AVAILABLE/no-evidence state.
        Path ledgerA = setupLedger(dir.resolve("a"), json, "fault-a.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerA, SEASON)) {
            byte[] diskBefore = Files.readAllBytes(ledgerA);
            String bodyBefore = DurableCanonicalStore.readBodyReadOnly(ledgerA);
            sl.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    throw new java.io.IOException("SIM_SF68_BEFORE_ATOMIC_MOVE");
                }
            });
            expectStoreFault(() -> sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"),
                    "pre-move persist failure throws");
            check(sl.fault().isPresent(), "persist failure enters sticky fault");
            var rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty()
                    && rec.materialEffectStatus() == ChildEffectStatus.NONE
                    && rec.entitlementEffectStatus() == ChildEffectStatus.NONE,
                    "pre-move failure leaves in-memory receipt completely unchanged");
            check(Arrays.equals(diskBefore, Files.readAllBytes(ledgerA)), "pre-move failure leaves disk bytes unchanged");
            check(DurableCanonicalStore.readBodyReadOnly(ledgerA).equals(bodyBefore), "pre-move failure leaves canonical body unchanged");
            expectIAEOrFault(() -> sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"), "sticky fault refuses later write");
        }
        try (SeasonLedger reopenedA = SeasonLedger.openExisting(ledgerA, SEASON)) {
            var rec = reopenedA.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                    && rec.slimefunEvidence().isEmpty(), "reopened after pre-move failure has no partial SF reservation");
        }

        // B) failure after atomic move (directory sync unconfirmed): disk contains ALL new fields together,
        //    never a partial subset; in-memory state is not reported as committed.
        Path ledgerB = setupLedger(dir.resolve("b"), json, "fault-b.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerB, SEASON)) {
            sl.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.AFTER_ATOMIC_MOVE_BEFORE_DIR_SYNC) {
                    throw new java.io.IOException("SIM_SF68_AFTER_ATOMIC_MOVE");
                }
            });
            expectStoreFault(() -> sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"),
                    "post-move dir-sync failure throws");
            var inMemory = sl.choiceReceipt(1, P1).orElseThrow();
            check(inMemory.status() == ReceiptStatus.AVAILABLE && inMemory.slimefunEvidence().isEmpty(),
                    "unconfirmed persist does not report committed in memory");
        }
        TreeMap<String, String> kvB = readKv(ledgerB);
        String prefix = "choice.c1." + P1 + ".";
        check(ReceiptStatus.IN_FLIGHT.name().equals(kvB.get(prefix + "status")), "atomic disk write has IN_FLIGHT");
        check("c1_t35_sf_mix".equals(kvB.get(prefix + "locked")), "atomic disk write has locked choice");
        check(ChildEffectStatus.PENDING.name().equals(kvB.get(prefix + "matStatus")), "atomic disk write has matStatus PENDING");
        check(ChildEffectStatus.NONE.name().equals(kvB.get(prefix + "entStatus")), "atomic disk write has entStatus NONE");
        check(kvB.get(prefix + "sfEvidence") != null && !"-".equals(kvB.get(prefix + "sfEvidence")),
                "atomic disk write has canonical sfEvidence in same canonical body");
        try (SeasonLedger reopenedB = SeasonLedger.openExisting(ledgerB, SEASON)) {
            var rec = reopenedB.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.IN_FLIGHT && rec.lockedChoiceId().equals("c1_t35_sf_mix")
                    && rec.slimefunEvidence().orElseThrow().equals(expected),
                    "post-move failure after cold reopen yields one complete IN_FLIGHT evidence state");
        }
    }

    private static void expectIAEOrFault(Runnable action, String msg) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            check(true, msg);
            return;
        }
        check(false, msg);
    }

    // ------------------------------------------------------------------
    // 5. Cold start strict validation: corrupt evidence/frozen fields rejected
    // ------------------------------------------------------------------

    private static void testColdReadBackCorruptionRejected(Path dir) throws Exception {
        Files.createDirectories(dir);
        String json = baseFrozenJson();
        Path base = setupLedger(dir, json, "base.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(base, SEASON)) {
            check(sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"), "base SF reservation for corruption tests");
        }
        TreeMap<String, String> baseKv = readKv(base);
        String prefix = "choice.c1." + P1 + ".";
        String sfKey = prefix + SlimefunFrozenChoiceEvidence.ATTACHED_FIELD;
        String baseEvidence = baseKv.get(sfKey);
        check(baseEvidence != null && !baseEvidence.isEmpty() && !"-".equals(baseEvidence),
                "base ledger contains sfEvidence field");
        FrozenSlimefunChoice sf = sfSpecFor(json, TierQualification.TIER_35, "c1_t35_sf_mix");
        String receiptId = SEASON + ":c1:" + P1 + RECEIPT_SUFFIX;

        int caseNo = 0;
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey, "garbage")),
                "garbage sfEvidence rejected on open");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey,
                        baseEvidence.replace("v=p3-sf-choice-evidence/v1", "v=p3-sf-choice-evidence/v2"))),
                "unknown evidence schema rejected on open");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey,
                        nonCanonicalEvidence(baseEvidence))),
                "non-canonical evidence line order rejected on open");

        SlimefunFrozenChoiceEvidence wrongPlayer = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                sf.catalog(), sf.approval(), sf.settlement(), SEASON, 1, P2,
                SEASON + ":c1:" + P2 + RECEIPT_SUFFIX, "c1_t35_sf_mix", sf.lines());
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey, wrongPlayer.encode())),
                "evidence bound to wrong player UUID rejected on open");

        SlimefunFrozenChoiceEvidence wrongChapter = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                sf.catalog(), sf.approval(), sf.settlement(), SEASON, 2, P1,
                SEASON + ":c2:" + P1 + RECEIPT_SUFFIX, "c1_t35_sf_mix", sf.lines());
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey, wrongChapter.encode())),
                "evidence bound to wrong chapter rejected on open");

        SlimefunFrozenChoiceEvidence wrongChoice = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                sf.catalog(), sf.approval(), sf.settlement(), SEASON, 1, P1,
                receiptId, "c1_t35_other", sf.lines());
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey, wrongChoice.encode())),
                "evidence bound to wrong choice rejected on open");

        List<RewardLine> changedQty = new ArrayList<>();
        for (RewardLine l : sf.lines()) {
            changedQty.add(l.id().equals("ELECTRIC_MOTOR")
                    ? new RewardLine(l.kind(), l.id(), l.quantity() + 1) : l);
        }
        SlimefunFrozenChoiceEvidence wrongQty = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                sf.catalog(), sf.approval(), sf.settlement(), SEASON, 1, P1, receiptId, "c1_t35_sf_mix", changedQty);
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey, wrongQty.encode())),
                "evidence with wrong quantity rejected on open");

        TreeMap<String, ApprovalEntry> driftedEntries = new TreeMap<>(sf.approval().entries());
        ApprovalEntry priorApproval = driftedEntries.get("PORTABLE_CRAFTER");
        check(priorApproval != null, "fixture approval entry present");
        driftedEntries.put("PORTABLE_CRAFTER", new ApprovalEntry("PORTABLE_CRAFTER",
                priorApproval.safetyApproved(), priorApproval.researchMappingVerified(),
                ResearchClaim.hasResearch("slimefun:portable_crafter_changed", 999L), false));
        FrozenApproval driftedApproval = new FrozenApproval(sf.approval().approvalId(),
                sf.approval().slimefunVersion(), sf.approval().catalogDigestSha256(), driftedEntries);
        SlimefunFrozenChoiceEvidence wrongApproval = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                sf.catalog(), driftedApproval, sf.settlement(), SEASON, 1, P1, receiptId, "c1_t35_sf_mix", sf.lines());
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey, wrongApproval.encode())),
                "evidence with drifted approval snapshot rejected on open");

        TreeMap<String, CatalogEntry> driftedCatalogMap = new TreeMap<>(sf.catalog().entries());
        driftedCatalogMap.put("COPPER_DUST", new CatalogEntry("COPPER_DUST", 0));
        FrozenCatalog driftedCatalog = new FrozenCatalog(sf.catalog().sourceVersion(), driftedCatalogMap,
                SlimefunFrozenRewardCatalog.computeDigest(driftedCatalogMap));
        FrozenApproval approvalForDriftedCatalog = new FrozenApproval(sf.approval().approvalId(),
                sf.approval().slimefunVersion(), driftedCatalog.digestSha256(), sf.approval().entries());
        SlimefunFrozenChoiceEvidence wrongCatalog = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                driftedCatalog, approvalForDriftedCatalog, sf.settlement(), SEASON, 1, P1, receiptId,
                "c1_t35_sf_mix", sf.lines());
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey, wrongCatalog.encode())),
                "evidence with drifted catalog snapshot rejected on open");

        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.remove(sfKey)),
                "missing sfEvidence on locked SF receipt rejected on open");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> kv.put(sfKey, "-")),
                "dash sfEvidence on locked SF receipt rejected on open");
        String orphanPlayer = "99999999-0000-4000-8000-000000000068";
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger",
                        kv -> kv.put("choice.c1." + orphanPlayer + ".sfEvidence", "-")),
                "orphaned sfEvidence without receipt status rejected on open");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger", kv -> {
                    String opts = kv.get(prefix + "options");
                    check(opts != null && opts.contains("IRON_INGOT:12"), "fixture option qty present");
                    kv.put(prefix + "options", opts.replace("IRON_INGOT:12", "IRON_INGOT:13"));
                }),
                "drifted receipt option map rejected on open");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger",
                        kv -> kv.put(prefix + "id", SEASON + ":c1:" + P2 + RECEIPT_SUFFIX)),
                "receipt sourceId mismatch rejected on open");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger",
                        kv -> kv.put(prefix + "entStatus", ChildEffectStatus.PENDING.name())),
                "SF receipt carrying entitlement child status rejected on open");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger",
                        kv -> kv.put(prefix + "status", ReceiptStatus.DONE.name())),
                "DONE SF receipt with PENDING package rejected on open");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger",
                        kv -> kv.put(prefix + "matStatus", ChildEffectStatus.DONE.name())),
                "IN_FLIGHT SF receipt cannot have completed package without DONE parent");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger",
                        kv -> kv.put(prefix + "matStatus", ChildEffectStatus.NONE.name())),
                "IN_FLIGHT SF receipt cannot erase pending package");
        expectCorrupt(copyMutate(base, dir, "c" + (++caseNo) + ".ledger",
                        kv -> kv.put("chapter.1.content.payloadB64", "AAAA")),
                "tampered frozen chapter content rejected on open");
    }

    private static String nonCanonicalEvidence(String encoded) {
        String marker = ";lines=";
        int idx = encoded.indexOf(marker);
        check(idx > 0, "evidence contains lines marker");
        String head = encoded.substring(0, idx + marker.length());
        List<String> tokens = new ArrayList<>(Arrays.asList(encoded.substring(idx + marker.length()).split(",", -1)));
        check(tokens.size() >= 2, "fixture evidence has multiple lines");
        java.util.Collections.reverse(tokens);
        return head + String.join(",", tokens);
    }

    private static Path copyMutate(Path base, Path dir, String name, Consumer<TreeMap<String, String>> mutator) throws Exception {
        Path copy = dir.resolve(name);
        Files.copy(base, copy, StandardCopyOption.REPLACE_EXISTING);
        TreeMap<String, String> kv = readKv(copy);
        mutator.accept(kv);
        writeKv(copy, kv);
        return copy;
    }

    private static void expectCorrupt(Path ledger, String msg) {
        try (SeasonLedger ignored = SeasonLedger.openExisting(ledger, SEASON)) {
            check(false, msg + " expected CORRUPT open failure");
        } catch (DurableCanonicalStore.StoreException ex) {
            check(ex.reason() == DurableCanonicalStore.Reason.CORRUPT,
                    msg + " expected CORRUPT but got " + ex.reason() + ": " + ex.getMessage());
        } catch (Throwable ex) {
            check(false, msg + " wrong exception type: " + ex);
        }
    }

    // ------------------------------------------------------------------
    // 6. IN_FLIGHT lock / PENDING / UNKNOWN / NOT_DELIVERED / explicit confirmation
    // ------------------------------------------------------------------

    private static void testInFlightLockedPendingUnknownAndConfirm(Path dir) throws Exception {
        String json = baseFrozenJson();
        Path ledger = setupLedger(dir.resolve("a"), json, "reconcile.ledger");
        SlimefunFrozenChoiceEvidence expected =
                expectedEvidence(json, 1, TierQualification.TIER_35, P1, "c1_t35_sf_mix");
        String acctFile = dir.resolve("a").resolve("reconcile-account.ledger").toString();

        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(Path.of(acctFile))) {
            check(sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"), "IN_FLIGHT reservation succeeds");
            var rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.IN_FLIGHT && rec.materialEffectStatus() == ChildEffectStatus.PENDING
                    && rec.slimefunEvidence().isPresent(),
                    "evidence existence alone never implies success or DONE");

            int[] calls = {0};
            var coord = new TypedRewardCoordinator(sl, acct, gateway(calls, true));
            check(!sl.beginChoiceClaim(1, P1, "c1_t35_sf_mix"), "old begin path refuses IN_FLIGHT SF receipt");
            check(!sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_only"), "other choice refused while IN_FLIGHT");
            var unknown = coord.reconcileInFlightChoice(1, P1, MaterialReconcileVerdict.UNKNOWN);
            check(unknown.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT && calls[0] == 0,
                    "explicit UNKNOWN keeps IN_FLIGHT and performs no delivery");
            var afterUnknown = sl.choiceReceipt(1, P1).orElseThrow();
            check(afterUnknown.status() == ReceiptStatus.IN_FLIGHT
                    && afterUnknown.materialEffectStatus() == ChildEffectStatus.PENDING
                    && afterUnknown.slimefunEvidence().orElseThrow().equals(expected),
                    "UNKNOWN leaves locked choice and evidence unchanged");

            check(sl.reconcileChoiceInFlight(1, P1, false), "explicit NOT_DELIVERED reopens receipt");
            var reopened = sl.choiceReceipt(1, P1).orElseThrow();
            check(reopened.status() == ReceiptStatus.AVAILABLE
                    && reopened.lockedChoiceId().equals("c1_t35_sf_mix")
                    && reopened.materialEffectStatus() == ChildEffectStatus.PENDING
                    && reopened.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && reopened.slimefunEvidence().orElseThrow().equals(expected),
                    "NOT_DELIVERED keeps locked option and evidence unchanged");
            check(!sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_only"),
                    "reopened locked receipt refuses reserving another choice");
            check(!sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_vanilla"),
                    "reopened locked receipt refuses legacy alternative");
            check(!sl.beginChoiceClaim(1, P1, "c1_t35_sf_mix"),
                    "old begin path refuses reopened receipt carrying SF evidence");
            var coordReopen = coord.claimChapterChoice(1, P1, "c1_t35_sf_mix");
            check(coordReopen.code() != ChoiceClaimCode.COMPLETED && calls[0] == 0,
                    "old coordinator refuses reopened SF receipt, no second reservation of other choice");
            var stillReopened = sl.choiceReceipt(1, P1).orElseThrow();
            check(stillReopened.status() == ReceiptStatus.AVAILABLE
                    && stillReopened.lockedChoiceId().equals("c1_t35_sf_mix")
                    && stillReopened.slimefunEvidence().orElseThrow().equals(expected),
                    "failed old path during reopen leaves lock/evidence untouched");

            check(sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"),
                    "same locked SF option can be atomically re-reserved after NOT_DELIVERED");
            var reReserved = sl.choiceReceipt(1, P1).orElseThrow();
            check(reReserved.status() == ReceiptStatus.IN_FLIGHT
                    && reReserved.lockedChoiceId().equals("c1_t35_sf_mix")
                    && reReserved.materialEffectStatus() == ChildEffectStatus.PENDING
                    && reReserved.slimefunEvidence().orElseThrow().encode().equals(expected.encode()),
                    "re-reservation preserves exact evidence and PENDING state");

            // Explicit manual confirmation path (synthetic status transition only; no reward is delivered here).
            check(sl.reconcileChoiceInFlight(1, P1, true), "explicit manual confirmation marks DONE");
            var confirmed = sl.choiceReceipt(1, P1).orElseThrow();
            check(confirmed.status() == ReceiptStatus.DONE
                    && confirmed.materialEffectStatus() == ChildEffectStatus.DONE
                    && confirmed.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && confirmed.slimefunEvidence().orElseThrow().equals(expected),
                    "confirmed DONE keeps evidence unchanged; evidence itself never auto-confirmed");
            check(coord.claimChapterChoice(1, P1, "c1_t35_sf_mix").code() == ChoiceClaimCode.NOT_AVAILABLE,
                    "DONE SF receipt refuses repeat claim");
        }

        // Coordinator explicit DELIVERED verdict path via verified manual reconcile (synthetic bytes only).
        Path ledger2 = setupLedger(dir.resolve("b"), json, "reconcile-delivered.ledger");
        Path acct2 = dir.resolve("b").resolve("reconcile-delivered-account.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger2, SEASON);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(acct2)) {
            check(sl.beginSlimefunChoiceClaim(1, P1, "c1_t35_sf_mix"), "second ledger reservation succeeds");
            int[] calls = {0};
            var coord = new TypedRewardCoordinator(sl, acct, gateway(calls, true));
            var delivered = coord.reconcileInFlightChoice(1, P1, MaterialReconcileVerdict.DELIVERED);
            check(delivered.code() == ChoiceClaimCode.COMPLETED && calls[0] == 0,
                    "explicit manual DELIVERED verdict completes without calling delivery gateway");
            var rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.DONE && rec.materialEffectStatus() == ChildEffectStatus.DONE
                    && rec.slimefunEvidence().orElseThrow().equals(expected),
                    "explicit DELIVERED preserves frozen evidence");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledger2, SEASON)) {
            check(reopened.choiceReceipt(1, P1).orElseThrow().status() == ReceiptStatus.DONE,
                    "confirmed SF receipt cold-reopens strictly");
        }
    }

    // ------------------------------------------------------------------
    // 7. Malformed frozen SF field aborts settlement atomically (no half-write)
    // ------------------------------------------------------------------

    private static void testMalformedFrozenFieldAbortsSettlementWithoutHalfWrite(Path dir) throws Exception {
        Files.createDirectories(dir);
        String badChoice = choice("c1_t10_bad", 10, "{\"TPA_COOLDOWN_COUPON\": 1}",
                slimefunChoice("c1_t10_bad", lines(
                        line("OTHER_TYPED", "TPA_COOLDOWN_COUPON", 1))));
        String badJson = singleSfFrozenJson(badChoice);
        String vanilla35 = choice("c1_t35_vanilla", 35, "{\"BREAD\": 32}", null);


        expectIAE(() -> TypedChapterRewardModels.parseFrozenRewardSpec(badJson),
                "unsupported slimefunChoice line kind", "malformed frozen SF field rejected by parser");

        Path ledger = dir.resolve("bad-freeze.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(ledger, SEASON, rulesFor(badJson))) {
            String bodyBefore = DurableCanonicalStore.readBodyReadOnly(ledger);
            expectIAE(() -> sl.creditObservation(1, "g_sf68", P1, "bad-ev-1", 10),
                    "unsupported slimefunChoice line kind", "malformed frozen field aborts settlement");
            check(!sl.isChapterCompleted(1), "failed settlement does not mark chapter COMPLETED");
            check(sl.choiceReceipt(1, P1).isEmpty(), "failed settlement creates no choice receipt");
            check(DurableCanonicalStore.readBodyReadOnly(ledger).equals(bodyBefore),
                    "failed settlement leaves on-disk ledger body unchanged (no half-write)");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledger, SEASON)) {
            check(!reopened.isChapterCompleted(1) && reopened.choiceReceipt(1, P1).isEmpty(),
                    "reopened ledger after failed settlement has no partial reward state");
        }
    }

    // ------------------------------------------------------------------
    // Shared helpers
    // ------------------------------------------------------------------

    private static DeliveryGateway gateway(int[] calls, boolean space) {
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

    private static void writeKv(Path ledgerFile, TreeMap<String, String> kv) throws Exception {
        String body = CanonicalKV.encode(SeasonLedger.HEADER, kv);
        Files.write(ledgerFile, DurableCanonicalStore.frameCanonicalBody(body));
    }
}
