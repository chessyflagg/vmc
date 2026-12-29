package io.wasteland.progression.season.slimefun;

import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.FrozenCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ApprovalEntry;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.FrozenApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.DisplayState;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.ItemProbe;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.PlayerProbe;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.RewardLine;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.SettlementContext;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.StackIdentity;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Pure tests for the independent frozen personal-choice receipt evidence model/codec.
 *
 * <p>No Bukkit, no ledger file, no inventory, no Slimefun runtime and no formal approval artifact.
 * The approval below is an explicitly test-only in-memory approval; it must never be promoted to
 * a formal Root approval. The test fixture lines are from the current design draft, not a locked
 * final reward pool.</p>
 */
public final class SlimefunFrozenChoiceEvidenceTest {
    private static final String TEST_APPROVAL_ID = "QA_ONLY_TEST_APPROVAL_NOT_FORMAL_T64";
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

    private static void expectUOE(Runnable action, String msg) {
        try {
            action.run();
        } catch (UnsupportedOperationException ex) {
            check(true, msg);
            return;
        } catch (Throwable ex) {
            check(false, msg + " wrong exception type: " + ex);
            return;
        }
        check(false, msg + " expected UnsupportedOperationException");
    }

    private static String keyOf(String id) {
        return "slimefun:" + id.toLowerCase(Locale.ROOT);
    }

    private static long ridOf(String id) {
        return Integer.toUnsignedLong(id.hashCode());
    }

    private static TreeMap<String, ApprovalEntry> testEntries() {
        TreeMap<String, ApprovalEntry> entries = new TreeMap<>();
        for (String id : List.of("ELECTRIC_MOTOR", "COPPER_WIRE")) {
            entries.put(id, ApprovalEntry.hasResearch(id, true, true, keyOf(id), ridOf(id)));
        }
        return entries;
    }

    private static FrozenApproval testApproval(FrozenCatalog catalog) {
        return new FrozenApproval(TEST_APPROVAL_ID, SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION,
                catalog.digestSha256(), testEntries());
    }

    private static ItemProbe item(String id, boolean unlocked) {
        return new ItemProbe(true, false, false, true, 64, true, keyOf(id), ridOf(id), unlocked, true);
    }

    private static SlimefunFrozenChoiceEvidence freeze(
            FrozenCatalog catalog, FrozenApproval approval, SettlementContext ctx,
            String seasonId, int chapterId, UUID player, String receiptId, String choiceId,
            List<RewardLine> lines) {
        return SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId, lines);
    }

    public static void main(String[] args) throws Exception {
        Path draftPath = Path.of(args.length > 0 ? args[0] : "P3-38-REWARD-DRAFT.json");
        String draftJson = Files.readString(draftPath, StandardCharsets.UTF_8);
        FrozenCatalog catalog = SlimefunFrozenRewardCatalog.freezeFromDraftJson(draftJson);
        check(catalog.entries().size() == 24, "draft catalog has 24 candidates; test fixture only, pool not locked");

        String seasonId = "t64-evidence-test";
        int chapterId = 5;
        UUID player = UUID.fromString("00000000-0000-0000-0000-000000000064");
        String choiceId = "c5_35_parts";
        String receiptId = seasonId + ":c5:" + player + ":choice";
        FrozenApproval approval = testApproval(catalog);
        SettlementContext ctx = new SettlementContext(1, SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION);

        // Draft fixture only (not a finalized reward pool): two SF lines + one vanilla line.
        List<RewardLine> fixtureLines = List.of(
                new RewardLine(LineKind.VANILLA_MATERIAL, "IRON_INGOT", 12),
                new RewardLine(LineKind.SLIMEFUN_ITEM, "ELECTRIC_MOTOR", 2),
                new RewardLine(LineKind.SLIMEFUN_ITEM, "COPPER_WIRE", 8));
        SlimefunFrozenChoiceEvidence evidence = freeze(catalog, approval, ctx,
                seasonId, chapterId, player, receiptId, choiceId, fixtureLines);

        testMetadataAndCodec(evidence, fixtureLines, catalog, approval, seasonId, chapterId, player, receiptId, choiceId);
        testContextBinding(evidence, catalog, approval, ctx, draftJson, seasonId, chapterId, player, receiptId, choiceId);
        testFrozenOptionAndReceiptBinding(evidence, seasonId, chapterId, player, receiptId, choiceId);
        testLiveEligibility(evidence, catalog, approval, ctx);
        testExactIdsWithoutMaterialFold(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId);
        testInvalidInputs(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId, fixtureLines);

        System.out.println("SLIMEFUN_FROZEN_CHOICE_EVIDENCE_TESTS_OK assertions=" + assertions);
    }

    private static void testMetadataAndCodec(
            SlimefunFrozenChoiceEvidence evidence, List<RewardLine> fixtureLines,
            FrozenCatalog catalog, FrozenApproval approval,
            String seasonId, int chapterId, UUID player, String receiptId, String choiceId) {
        check(evidence.seasonId().equals(seasonId), "season bound");
        check(evidence.chapterId() == chapterId, "chapter bound");
        check(evidence.player().equals(player), "player bound");
        check(evidence.receiptId().equals(receiptId), "existing unique choice receipt ID bound");
        check(evidence.choiceId().equals(choiceId), "choice ID bound");
        check(evidence.settlementEra() == 1, "settlement era frozen as 1");
        check(evidence.slimefunVersion().equals("4.1.86"), "native metadata version 4.1.86 (not Legacy4.1.86)");
        check(evidence.catalogDigestSha256().equals(catalog.digestSha256()), "catalog digest bound");
        check(evidence.approvalId().equals(TEST_APPROVAL_ID), "approval ID bound");
        check(evidence.approvalDigestSha256().equals(SlimefunFrozenChoiceEvidence.approvalDigestSha256(approval)),
                "approval SHA-256 bound");

        check(evidence.lines().size() == 3, "all mixed lines retained");
        check(evidence.lines().get(0).kind() == LineKind.SLIMEFUN_ITEM
                && evidence.lines().get(0).id().equals("COPPER_WIRE") && evidence.lines().get(0).quantity() == 8,
                "SF lines canonical first, exact id/qty");
        check(evidence.lines().get(1).kind() == LineKind.SLIMEFUN_ITEM
                && evidence.lines().get(1).id().equals("ELECTRIC_MOTOR") && evidence.lines().get(1).quantity() == 2,
                "second SF line exact id/qty");
        check(evidence.lines().get(2).kind() == LineKind.VANILLA_MATERIAL
                && evidence.lines().get(2).id().equals("IRON_INGOT") && evidence.lines().get(2).quantity() == 12,
                "vanilla line retained as explicit kind");
        check(evidence.slimefunLines().size() == 2, "two SF lines");

        GroupRequest request = evidence.toGroupRequest();
        check(request.optionId().equals(choiceId) && request.lines().size() == 3, "resolver request keeps exact option and lines");
        check(request.lines().equals(fixtureLines.stream()
                .sorted((a, b) -> a.kind() == b.kind() ? a.id().compareTo(b.id())
                        : Integer.compare(a.kind().ordinal(), b.kind().ordinal()))
                .toList()), "resolver request uses canonical line order");

        String encoded = evidence.encode();
        check(encoded.equals(evidence.encode()), "deterministic canonical encoding");
        check(encoded.matches("[ -~]+") && !encoded.contains("|") && !encoded.contains(" "),
                "CanonicalKV-safe printable ASCII without pipe/space");
        check(!encoded.contains("selectable") && !encoded.contains("eligible") && !encoded.contains("preview")
                        && !encoded.contains("token") && !encoded.contains("grant"),
                "evidence carries no eligibility verdict, preview, token or grant");
        check(SlimefunFrozenChoiceEvidence.decode(encoded).equals(evidence), "encode/decode round-trip equality");
        check(SlimefunFrozenChoiceEvidence.decodeOptional(encoded).orElseThrow().equals(evidence), "optional decode round-trip");

        check(SlimefunFrozenChoiceEvidence.decodeOptional(null).isEmpty(), "null optional field = old receipt");
        check(SlimefunFrozenChoiceEvidence.decodeOptional("").isEmpty(), "empty optional field = old receipt");
        check(SlimefunFrozenChoiceEvidence.decodeOptional("-").isEmpty(), "dash optional field = old receipt");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decodeOptional("garbage"), "field count", "garbage evidence fails closed");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(null), "empty evidence", "null decode fails closed");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(""), "empty evidence", "empty decode fails closed");

        String linePrefix = encoded.substring(0, encoded.indexOf(";lines=") + ";lines=".length());
        List<String> lineTokens = new ArrayList<>(Arrays.asList(encoded.substring(linePrefix.length()).split(",", -1)));
        Collections.reverse(lineTokens);
        String nonCanonical = linePrefix + String.join(",", lineTokens);
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(nonCanonical), "non-canonical", "reordered lines rejected");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(encoded.replace(":8", ":08")), "non-canonical",
                "leading-zero quantity rejected");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(encoded + ";extra=x"), "field count", "extra field rejected");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(encoded.replace(";era=1", ";era=2")), "ERA_MISMATCH",
                "message with wrong chapter era rejected");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(encoded.replace(";sfv=4.1.86", ";sfv=Legacy4.1.86")),
                "VERSION_MISMATCH", "Legacy4.1.86 spelling rejected for native version");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(encoded.replace("v=" + SlimefunFrozenChoiceEvidence.SCHEMA,
                "v=p3-sf-choice-evidence/v9")), "schema", "unknown evidence schema rejected");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(encoded.replace(";choice=" + choiceId, ";choice=c5_35_bad id")),
                "choiceId", "malformed choiceId rejected");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.decode(encoded.replace(";receipt=" + receiptId,
                ";receipt=t64-evidence-test:c5:" + player + ":pool")), "receiptId", "non-choice receipt ID rejected");

        // Input list defensively copied; returned lines immutable.
        List<RewardLine> mutableSource = new ArrayList<>(fixtureLines);
        SlimefunFrozenChoiceEvidence copy = freeze(catalog, approval,
                new SettlementContext(1, SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION),
                seasonId, chapterId, player, receiptId, choiceId, mutableSource);
        mutableSource.clear();
        check(copy.lines().size() == 3 && copy.encode().equals(encoded), "input list mutation cannot alter frozen evidence");
        expectUOE(() -> evidence.lines().add(new SlimefunFrozenChoiceEvidence.EvidenceLine(
                LineKind.SLIMEFUN_ITEM, "STEEL_INGOT", 1)), "returned lines are immutable");
    }

    private static void testContextBinding(
            SlimefunFrozenChoiceEvidence evidence, FrozenCatalog catalog, FrozenApproval approval,
            SettlementContext ctx, String draftJson,
            String seasonId, int chapterId, UUID player, String receiptId, String choiceId) {
        evidence.requireFrozenContext(catalog, approval, ctx);
        check(evidence.requireAndCreateLiveResolver(catalog, approval, ctx) != null, "live resolver created only after binding");

        expectIAE(() -> evidence.requireFrozenContext(null, approval, ctx), "CATALOG_MISSING", "missing catalog blocked");
        expectIAE(() -> evidence.requireFrozenContext(catalog, null, ctx), "APPROVAL_MISSING", "missing approval blocked");
        expectIAE(() -> evidence.requireFrozenContext(catalog, approval, null), "SETTLEMENT_MISSING", "missing settlement blocked");
        expectIAE(() -> evidence.requireFrozenContext(catalog, approval, new SettlementContext(2, "4.1.86")),
                "ERA_MISMATCH", "different live era cannot reuse evidence");
        expectIAE(() -> evidence.requireFrozenContext(catalog, approval, new SettlementContext(1, "4.1.87")),
                "VERSION_MISMATCH", "different live native version cannot reuse evidence");
        expectIAE(() -> evidence.requireFrozenContext(catalog, approval, new SettlementContext(1, "Legacy4.1.86")),
                "VERSION_MISMATCH", "Legacy4.1.86 runtime rejected");

        FrozenApproval otherId = new FrozenApproval(TEST_APPROVAL_ID + "_OTHER",
                SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, catalog.digestSha256(), testEntries());
        expectIAE(() -> evidence.requireFrozenContext(catalog, otherId, ctx), "APPROVAL_ID_MISMATCH",
                "different approval ID blocked even with same entries/digest");

        TreeMap<String, ApprovalEntry> changedEntries = testEntries();
        changedEntries.put("COPPER_WIRE", ApprovalEntry.hasResearch("COPPER_WIRE", false, true,
                keyOf("COPPER_WIRE"), ridOf("COPPER_WIRE")));
        FrozenApproval changedDecision = new FrozenApproval(TEST_APPROVAL_ID,
                SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, catalog.digestSha256(), changedEntries);
        expectIAE(() -> evidence.requireFrozenContext(catalog, changedDecision, ctx), "APPROVAL_DIGEST_MISMATCH",
                "changed safety decision blocked by approval digest");

        FrozenApproval legacyApproval = new FrozenApproval(TEST_APPROVAL_ID, "Legacy4.1.86",
                catalog.digestSha256(), testEntries());
        expectIAE(() -> evidence.requireFrozenContext(catalog, legacyApproval, ctx), "VERSION_MISMATCH",
                "approval spelled Legacy4.1.86 rejected");

        String mutatedDraft = draftJson.replace("\"PORTABLE_CRAFTER\": {\"minEra\":0", "\"PORTABLE_CRAFTER\": {\"minEra\":1");
        FrozenCatalog changedCatalog = SlimefunFrozenRewardCatalog.freezeFromDraftJson(mutatedDraft);
        check(!changedCatalog.digestSha256().equals(catalog.digestSha256()), "catalog change alters catalog digest");
        expectIAE(() -> evidence.requireFrozenContext(changedCatalog, approval, ctx), "CATALOG_DIGEST_MISMATCH",
                "changed candidate catalog cannot reuse evidence");
        FrozenApproval approvalForChangedCatalog = new FrozenApproval(TEST_APPROVAL_ID,
                SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, changedCatalog.digestSha256(), testEntries());
        expectIAE(() -> evidence.requireFrozenContext(catalog, approvalForChangedCatalog, ctx), "APPROVAL_STALE",
                "approval bound to changed catalog rejected against old evidence");

        // Approval digest covers every security-relevant part of the frozen approval.
        String baseDigest = SlimefunFrozenChoiceEvidence.approvalDigestSha256(approval);
        FrozenApproval renamed = new FrozenApproval(TEST_APPROVAL_ID + "_B",
                SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, catalog.digestSha256(), testEntries());
        check(!baseDigest.equals(SlimefunFrozenChoiceEvidence.approvalDigestSha256(renamed)), "digest covers approvalId");

        TreeMap<String, ApprovalEntry> unsafe = testEntries();
        unsafe.put("COPPER_WIRE", ApprovalEntry.hasResearch("COPPER_WIRE", false, true,
                keyOf("COPPER_WIRE"), ridOf("COPPER_WIRE")));
        check(!baseDigest.equals(SlimefunFrozenChoiceEvidence.approvalDigestSha256(new FrozenApproval(
                TEST_APPROVAL_ID, SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, catalog.digestSha256(), unsafe))),
                "digest covers safetyApproved");

        TreeMap<String, ApprovalEntry> unverified = testEntries();
        unverified.put("COPPER_WIRE", ApprovalEntry.hasResearch("COPPER_WIRE", true, false,
                keyOf("COPPER_WIRE"), ridOf("COPPER_WIRE")));
        check(!baseDigest.equals(SlimefunFrozenChoiceEvidence.approvalDigestSha256(new FrozenApproval(
                TEST_APPROVAL_ID, SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, catalog.digestSha256(), unverified))),
                "digest covers researchMappingVerified");

        TreeMap<String, ApprovalEntry> otherKey = testEntries();
        otherKey.put("COPPER_WIRE", ApprovalEntry.hasResearch("COPPER_WIRE", true, true,
                "slimefun:other", ridOf("COPPER_WIRE")));
        check(!baseDigest.equals(SlimefunFrozenChoiceEvidence.approvalDigestSha256(new FrozenApproval(
                TEST_APPROVAL_ID, SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, catalog.digestSha256(), otherKey))),
                "digest covers research key");

        TreeMap<String, ApprovalEntry> otherIdValue = testEntries();
        otherIdValue.put("COPPER_WIRE", ApprovalEntry.hasResearch("COPPER_WIRE", true, true,
                keyOf("COPPER_WIRE"), ridOf("COPPER_WIRE") + 1L));
        check(!baseDigest.equals(SlimefunFrozenChoiceEvidence.approvalDigestSha256(new FrozenApproval(
                TEST_APPROVAL_ID, SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, catalog.digestSha256(), otherIdValue))),
                "digest covers numeric research ID");

        TreeMap<String, ApprovalEntry> noResearchDenied = testEntries();
        noResearchDenied.put("BANDAGE", ApprovalEntry.noResearch("BANDAGE", true, true, false));
        TreeMap<String, ApprovalEntry> noResearchApproved = testEntries();
        noResearchApproved.put("BANDAGE", ApprovalEntry.noResearch("BANDAGE", true, true, true));
        check(!SlimefunFrozenChoiceEvidence.approvalDigestSha256(new FrozenApproval(TEST_APPROVAL_ID,
                        SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, catalog.digestSha256(), noResearchDenied))
                        .equals(SlimefunFrozenChoiceEvidence.approvalDigestSha256(new FrozenApproval(TEST_APPROVAL_ID,
                                SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION, catalog.digestSha256(), noResearchApproved))),
                "digest covers noResearchApproved decision");
        expectIAE(() -> SlimefunFrozenChoiceEvidence.approvalDigestSha256(null), "APPROVAL_MISSING",
                "null approval digest fails closed");
    }

    private static void testFrozenOptionAndReceiptBinding(
            SlimefunFrozenChoiceEvidence evidence,
            String seasonId, int chapterId, UUID player, String receiptId, String choiceId) {
        TreeMap<String, Integer> expected = new TreeMap<>();
        expected.put("ELECTRIC_MOTOR", 2);
        expected.put("COPPER_WIRE", 8);
        expected.put("IRON_INGOT", 12);
        check(evidence.matchesFrozenOption(expected), "explicit lines exactly match frozen option map");
        check(evidence.matchesFrozenOption(Collections.unmodifiableMap(expected)), "matches immutable option map");

        TreeMap<String, Integer> missingVanilla = new TreeMap<>(expected);
        missingVanilla.remove("IRON_INGOT");
        check(!evidence.matchesFrozenOption(missingVanilla), "missing mixed vanilla line rejected");
        TreeMap<String, Integer> extra = new TreeMap<>(expected);
        extra.put("TECH_BOX_ERA2", 1);
        check(!evidence.matchesFrozenOption(extra), "extra untyped/stub line rejected");
        TreeMap<String, Integer> changedQty = new TreeMap<>(expected);
        changedQty.put("COPPER_WIRE", 7);
        check(!evidence.matchesFrozenOption(changedQty), "altered SF quantity rejected");
        check(!evidence.matchesFrozenOption(null), "null option rejected");

        evidence.requireSameExistingChoiceReceipt(seasonId, chapterId, player, receiptId, choiceId);
        expectIAE(() -> evidence.requireSameExistingChoiceReceipt("other-season", chapterId, player, receiptId, choiceId),
                "RECEIPT_BINDING_MISMATCH", "other season rejected");
        expectIAE(() -> evidence.requireSameExistingChoiceReceipt(seasonId, 6, player, receiptId, choiceId),
                "RECEIPT_BINDING_MISMATCH", "other chapter rejected");
        UUID otherPlayer = UUID.fromString("00000000-0000-0000-0000-000000000065");
        expectIAE(() -> evidence.requireSameExistingChoiceReceipt(seasonId, chapterId, otherPlayer, receiptId, choiceId),
                "RECEIPT_BINDING_MISMATCH", "other player rejected");
        expectIAE(() -> evidence.requireSameExistingChoiceReceipt(seasonId, chapterId, player,
                        seasonId + ":c5:" + player + ":pool", choiceId),
                "RECEIPT_BINDING_MISMATCH", "pool receipt cannot use choice evidence");
        expectIAE(() -> evidence.requireSameExistingChoiceReceipt(seasonId, chapterId, player, receiptId, "c5_35_storage"),
                "RECEIPT_BINDING_MISMATCH", "different locked choice rejected");
        expectIAE(() -> evidence.requireSameExistingChoiceReceipt(seasonId, chapterId, player, receiptId, null),
                "RECEIPT_BINDING_MISMATCH", "missing locked choice rejected");
    }

    private static void testLiveEligibility(
            SlimefunFrozenChoiceEvidence evidence, FrozenCatalog catalog, FrozenApproval approval, SettlementContext ctx) {
        PlayerProbe ready = new PlayerProbe(true, true, true, true, true);
        Map<String, ItemProbe> good = new HashMap<>();
        good.put("ELECTRIC_MOTOR", item("ELECTRIC_MOTOR", true));
        good.put("COPPER_WIRE", item("COPPER_WIRE", true));

        SlimefunRewardEligibilityResolver resolver = evidence.requireAndCreateLiveResolver(catalog, approval, ctx);
        GroupVerdict ok = resolver.evaluateGroup(evidence.toGroupRequest(), ready, good::get);
        check(ok.applicable() && ok.selectable() && ok.displayState() == DisplayState.ELIGIBLE, "live eligible group accepted");
        check(ok.slimefunLineCount() == 2 && ok.slimefunVerdicts().size() == 2, "all SF lines evaluated");
        check(evidence.acceptsGroupVerdict(ok), "exact eligible verdict accepted");

        String frozenBefore = evidence.encode();
        Map<String, ItemProbe> notResearched = new HashMap<>(good);
        notResearched.put("COPPER_WIRE", item("COPPER_WIRE", false));
        GroupVerdict nr = resolver.evaluateGroup(evidence.toGroupRequest(), ready, notResearched::get);
        check(!nr.selectable() && nr.displayState() == DisplayState.BLOCKED
                && nr.primaryFailure() == SlimefunRewardFailure.NOT_RESEARCHED, "one unresearched SF line blocks whole mixed group");
        check(!evidence.acceptsGroupVerdict(nr), "blocked unresearched verdict rejected");
        check(evidence.encode().equals(frozenBefore), "failed live check never rewrites frozen evidence");

        Map<String, ItemProbe> disabled = new HashMap<>(good);
        disabled.put("ELECTRIC_MOTOR", new ItemProbe(true, true, false, true, 64, true,
                keyOf("ELECTRIC_MOTOR"), ridOf("ELECTRIC_MOTOR"), true, true));
        GroupVerdict dg = resolver.evaluateGroup(evidence.toGroupRequest(), ready, disabled::get);
        check(dg.primaryFailure() == SlimefunRewardFailure.ITEM_DISABLED && !evidence.acceptsGroupVerdict(dg),
                "disabled SF item leaves receipt waiting, never selects a fallback");

        Map<String, ItemProbe> worldDisabled = new HashMap<>(good);
        worldDisabled.put("COPPER_WIRE", new ItemProbe(true, false, true, true, 64, true,
                keyOf("COPPER_WIRE"), ridOf("COPPER_WIRE"), true, true));
        GroupVerdict wg = resolver.evaluateGroup(evidence.toGroupRequest(), ready, worldDisabled::get);
        check(wg.primaryFailure() == SlimefunRewardFailure.WORLD_DISABLED && !evidence.acceptsGroupVerdict(wg),
                "world-disabled SF item blocks whole mixed group");

        GroupVerdict pending = resolver.evaluateGroup(evidence.toGroupRequest(),
                new PlayerProbe(true, true, true, true, false), good::get);
        check(!pending.selectable() && pending.displayState() == DisplayState.PENDING_RECHECK
                && pending.primaryFailure() == SlimefunRewardFailure.PROFILE_NOT_LOADED
                && !evidence.acceptsGroupVerdict(pending), "unloaded profile is pending recheck, never selectable");

        Map<String, ItemProbe> mappingMismatch = new HashMap<>(good);
        mappingMismatch.put("ELECTRIC_MOTOR", new ItemProbe(true, false, false, true, 64, true,
                "slimefun:some_other_research", ridOf("ELECTRIC_MOTOR"), true, true));
        GroupVerdict mg = resolver.evaluateGroup(evidence.toGroupRequest(), ready, mappingMismatch::get);
        check(mg.primaryFailure() == SlimefunRewardFailure.RESEARCH_MAPPING_MISMATCH && !evidence.acceptsGroupVerdict(mg),
                "live research mapping mismatch blocks group");

        Map<String, ItemProbe> badIdentity = new HashMap<>(good);
        badIdentity.put("ELECTRIC_MOTOR", new ItemProbe(true, false, false, false, 64, true,
                keyOf("ELECTRIC_MOTOR"), ridOf("ELECTRIC_MOTOR"), true, true));
        GroupVerdict ig = resolver.evaluateGroup(evidence.toGroupRequest(), ready, badIdentity::get);
        check(ig.primaryFailure() == SlimefunRewardFailure.ITEM_IDENTITY_MISMATCH && !evidence.acceptsGroupVerdict(ig),
                "invalid SF template identity blocks group");

        // A forged/partial verdict object cannot satisfy the acceptance helper.
        check(!evidence.acceptsGroupVerdict(null), "null verdict rejected");
        check(!evidence.acceptsGroupVerdict(new GroupVerdict(true, DisplayState.ELIGIBLE, true,
                null, List.of(), List.of(), 0)), "empty SF verdict list rejected");
        CandidateVerdict forgedCopper = new CandidateVerdict("COPPER_WIRE", 8, 1, DisplayState.ELIGIBLE, true,
                null, List.of(), keyOf("COPPER_WIRE"));
        check(!evidence.acceptsGroupVerdict(new GroupVerdict(true, DisplayState.ELIGIBLE, true,
                null, List.of(), List.of(forgedCopper, forgedCopper), 2)), "duplicate/wrong SF verdict rejected");
        CandidateVerdict wrongQty = new CandidateVerdict("COPPER_WIRE", 7, 1, DisplayState.ELIGIBLE, true,
                null, List.of(), keyOf("COPPER_WIRE"));
        CandidateVerdict motor = new CandidateVerdict("ELECTRIC_MOTOR", 2, 1, DisplayState.ELIGIBLE, true,
                null, List.of(), keyOf("ELECTRIC_MOTOR"));
        check(!evidence.acceptsGroupVerdict(new GroupVerdict(true, DisplayState.ELIGIBLE, true,
                null, List.of(), List.of(wrongQty, motor), 2)), "wrong SF quantity verdict rejected");
        CandidateVerdict futureEra = new CandidateVerdict("COPPER_WIRE", 8, 2, DisplayState.ELIGIBLE, true,
                null, List.of(), keyOf("COPPER_WIRE"));
        check(!evidence.acceptsGroupVerdict(new GroupVerdict(true, DisplayState.ELIGIBLE, true,
                null, List.of(), List.of(futureEra, motor), 2)), "minEra above frozen era rejected");
    }

    private static void testExactIdsWithoutMaterialFold(
            FrozenCatalog catalog, FrozenApproval approval, SettlementContext ctx,
            String seasonId, int chapterId, UUID player, String receiptId, String choiceId) {
        SlimefunFrozenChoiceEvidence copper = freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(new RewardLine(LineKind.SLIMEFUN_ITEM, "COPPER_DUST", 2)));
        SlimefunFrozenChoiceEvidence gold = freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(new RewardLine(LineKind.SLIMEFUN_ITEM, "GOLD_DUST", 2)));
        check(catalog.lookup("COPPER_DUST").isEmpty() && catalog.lookup("GOLD_DUST").isEmpty(),
                "unknown copper/gold dust are absent from frozen candidate catalog");
        check(!copper.encode().equals(gold.encode()), "same-material distinct SF IDs never fold to one evidence");
        check(copper.lines().get(0).id().equals("COPPER_DUST") && gold.lines().get(0).id().equals("GOLD_DUST"),
                "exact SF IDs preserved by codec");
        check(SlimefunFrozenChoiceEvidence.decode(copper.encode()).lines().get(0).id().equals("COPPER_DUST"),
                "exact SF ID survives decode");

        PlayerProbe ready = new PlayerProbe(true, true, true, true, true);
        GroupVerdict copperVerdict = copper.requireAndCreateLiveResolver(catalog, approval, ctx)
                .evaluateGroup(copper.toGroupRequest(), ready, id -> item(id, true));
        check(copperVerdict.primaryFailure() == SlimefunRewardFailure.UNKNOWN_ID && !copper.acceptsGroupVerdict(copperVerdict),
                "unknown COPPER_DUST rejected by live resolver even if evidence line is well-formed");
        GroupVerdict goldVerdict = gold.requireAndCreateLiveResolver(catalog, approval, ctx)
                .evaluateGroup(gold.toGroupRequest(), ready, id -> item(id, true));
        check(goldVerdict.primaryFailure() == SlimefunRewardFailure.UNKNOWN_ID && !gold.acceptsGroupVerdict(goldVerdict),
                "unknown GOLD_DUST rejected by live resolver");

        // Reuse the existing clone identity checker: one exact ID cannot substitute another on same Material.
        StackIdentity before = new StackIdentity(true, "COPPER_DUST", "COPPER_DUST", "GLOWSTONE_DUST", 1);
        StackIdentity afterCopper = new StackIdentity(true, "COPPER_DUST", "COPPER_DUST", "GLOWSTONE_DUST", 2);
        StackIdentity afterGold = new StackIdentity(true, "GOLD_DUST", "GOLD_DUST", "GLOWSTONE_DUST", 2);
        StackIdentity afterVanilla = StackIdentity.vanillaOnly("GLOWSTONE_DUST", 2);
        check(SlimefunRewardEligibility.verifyClone(before, "COPPER_DUST", afterCopper, 2).ok(),
                "exact cloned SF identity accepted");
        check(SlimefunRewardEligibility.verifyClone(before, "COPPER_DUST", afterGold, 2).primaryFailure()
                        == SlimefunRewardFailure.CLONE_IDENTITY_MISMATCH,
                "different SF ID with same Material rejected");
        check(SlimefunRewardEligibility.verifyClone(before, "COPPER_DUST", afterVanilla, 2).primaryFailure()
                        == SlimefunRewardFailure.CLONE_IDENTITY_MISMATCH,
                "vanilla Material lookalike rejected");
        check(SlimefunRewardEligibility.verifyClone(before, "COPPER_DUST",
                        new StackIdentity(true, "COPPER_DUST", "COPPER_DUST", "GLOWSTONE_DUST", 1), 2).primaryFailure()
                        == SlimefunRewardFailure.CLONE_AMOUNT_MISMATCH,
                "clone quantity mismatch rejected");
    }

    private static void testInvalidInputs(
            FrozenCatalog catalog, FrozenApproval approval, SettlementContext ctx,
            String seasonId, int chapterId, UUID player, String receiptId, String choiceId,
            List<RewardLine> validLines) {
        RewardLine sf = new RewardLine(LineKind.SLIMEFUN_ITEM, "STEEL_INGOT", 4);

        expectIAE(() -> freeze(catalog, approval, ctx, "bad season!", chapterId, player, receiptId, choiceId, validLines),
                "seasonId", "malformed seasonId rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, 0, player, receiptId, choiceId, validLines),
                "chapterId", "chapter 0 rejected");
        expectIAE(() -> freeze(catalog, approval, new SettlementContext(0, "4.1.86"), seasonId, chapterId,
                player, receiptId, choiceId, validLines), "ERA_MISMATCH", "wrong settlement era rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player,
                seasonId + ":c5:" + player + ":bonus", choiceId, validLines), "receiptId", "bonus receipt ID rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, null, receiptId, choiceId, validLines),
                "player UUID", "null player rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, "bad choice!", validLines),
                "choiceId", "malformed choiceId rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId, List.of()),
                "non-empty", "empty lines rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId, null),
                "non-empty", "null lines rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                Arrays.asList(sf, null)), "null evidence line", "null line rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(new RewardLine(LineKind.SLIMEFUN_ITEM, "STEEL_INGOT", 0))), "quantity", "zero quantity rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(new RewardLine(LineKind.SLIMEFUN_ITEM, "STEEL_INGOT", 65))), "quantity", "quantity over 64 rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(new RewardLine(LineKind.SLIMEFUN_ITEM, "steel_ingot", 4))), "Slimefun item id",
                "lowercase SF id rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(new RewardLine(LineKind.VANILLA_MATERIAL, "XP", 1))), "vanilla material id",
                "custom/non-vanilla key in vanilla line rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(new RewardLine(LineKind.OTHER_TYPED, "TECH_BOX_ERA2", 1))), "unsupported evidence line kind",
                "future/other typed line rejected by v1 evidence");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(sf, new RewardLine(LineKind.VANILLA_MATERIAL, "STEEL_INGOT", 1))), "duplicate/ambiguous",
                "same raw id across SF and vanilla kinds rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(sf, sf)), "duplicate/ambiguous", "duplicate SF line rejected");
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId,
                List.of(new RewardLine(LineKind.VANILLA_MATERIAL, "IRON_INGOT", 1))), "at least one Slimefun",
                "vanilla-only evidence rejected (old vanilla receipts never get SF evidence)");

        List<RewardLine> tooMany = new ArrayList<>();
        for (int i = 0; i < SlimefunRewardEligibility.MAX_GROUP_LINES + 1; i++) {
            tooMany.add(new RewardLine(LineKind.SLIMEFUN_ITEM, "ID" + i, 1));
        }
        expectIAE(() -> freeze(catalog, approval, ctx, seasonId, chapterId, player, receiptId, choiceId, tooMany),
                "too many evidence lines", "more than 16 lines rejected");
        expectIAE(() -> freeze(null, approval, ctx, seasonId, chapterId, player, receiptId, choiceId, validLines),
                "CATALOG_MISSING", "null catalog at freeze rejected");
        expectIAE(() -> freeze(catalog, null, ctx, seasonId, chapterId, player, receiptId, choiceId, validLines),
                "APPROVAL_MISSING", "null approval at freeze rejected");
        expectIAE(() -> freeze(catalog, approval, null, seasonId, chapterId, player, receiptId, choiceId, validLines),
                "SETTLEMENT_MISSING", "null settlement at freeze rejected");
        expectIAE(() -> freeze(catalog, new FrozenApproval(TEST_APPROVAL_ID, "Legacy4.1.86",
                        catalog.digestSha256(), testEntries()), new SettlementContext(1, "Legacy4.1.86"),
                seasonId, chapterId, player, receiptId, choiceId, validLines), "VERSION_MISMATCH",
                "Legacy4.1.86 approval cannot freeze evidence");
    }
}
