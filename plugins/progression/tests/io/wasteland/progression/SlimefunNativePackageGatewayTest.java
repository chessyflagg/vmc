package io.wasteland.progression;

import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonLedger.SlimefunChoiceContext;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.DeliveryGateway;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.ClaimCode;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.ClaimOutcome;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PackageResult;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.Preparation;
import io.wasteland.progression.season.TypedChapterRewardModels;
import io.wasteland.progression.season.TypedChapterRewardModels.ChildEffectStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.ClassifiedRewardPayload;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedChoiceReceipt;
import io.wasteland.progression.season.TypedRewardCoordinator;
import io.wasteland.progression.season.TypedRewardCoordinator.ChoiceClaimCode;
import io.wasteland.progression.season.TypedRewardCoordinator.MaterialReconcileVerdict;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence.EvidenceLine;
import io.wasteland.progression.season.slimefun.SlimefunReadOnlyAdapter.PreparedPackage;
import io.wasteland.progression.season.slimefun.SlimefunReadOnlyAdapter.PreparedStack;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.DisplayState;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.RewardLine;
import io.wasteland.progression.season.slimefun.SlimefunRewardFailure;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * Pure synthetic policy tests for {@link SlimefunNativePackageGateway} and the native service
 * routing helper. No Bukkit server, real Slimefun runtime, real player inventory, formal approval
 * or formal reward data is used; the catalog/approval below are QA_ONLY synthetic fixtures.
 * This class is prepared for Root execution and is not claimed to have been run here.
 */
public final class SlimefunNativePackageGatewayTest {
    private static final String SEASON = "season-sf80";
    private static final String MIXED = "c1_t35_sf_mix";
    private static final UUID P1 = UUID.fromString("11111111-0000-4000-8000-000000000080");
    private static final UUID P2 = UUID.fromString("22222222-0000-4000-8000-000000000080");
    private static final UUID P3 = UUID.fromString("33333333-0000-4000-8000-000000000080");
    private static final UUID P4 = UUID.fromString("44444444-0000-4000-8000-000000000080");
    private static final UUID P_OTHER = UUID.fromString("99999999-0000-4000-8000-000000000080");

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

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Path.of(args.length > 0 ? args[0] : "build/test-tmp/p3-sf-native-80");
        Files.createDirectories(tmpRoot);

        testMixedPackageFullSlotsAndSuccess(tmpRoot.resolve("mixed"));
        testPrepareFailureBranchesAndWrongResearch(tmpRoot.resolve("failure"));
        testCommitRecheckRejectsChanges(tmpRoot.resolve("recheck"));
        testWriteSaveReadbackUncertain(tmpRoot.resolve("uncertain"));
        testCoordinatorSuccessDuplicateAndColdRestartReconcile(tmpRoot.resolve("coordinator"));
        testRoutingHelperSeparatesLegacyAndSf(tmpRoot.resolve("routing"));

        System.out.println("SLIMEFUN_NATIVE_PACKAGE_GATEWAY_TESTS_OK assertions=" + assertions);
    }

    // ------------------------------------------------------------------
    // QA_ONLY synthetic frozen chapter fixture (not formal pool/approval)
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
                  "binding": {"seasonId": "season-sf80", "chapterId": 1, "choiceId": "%s", "receiptKind": "PERSONAL_CHOICE"},
                  "catalog": {"sourceVersion": "QA_ONLY_SYNTHETIC_CATALOG_T80", "entries": [
                    {"id": "BANDAGE", "minEra": 0},
                    {"id": "ELECTRIC_MOTOR", "minEra": 0},
                    {"id": "PORTABLE_CRAFTER", "minEra": 0}
                  ]},
                  "approval": {"approvalId": "QA_ONLY_TEST_APPROVAL_NOT_FORMAL_T80", "entries": [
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
                  "seasonId": "season-sf80",
                  "chapterId": 1,
                  "era": 0,
                  "rewardDefinition": {
                    "tier10Choices": [ %s ],
                    "tier35Choices": [ %s ],
                    "guaranteedMementoId": "MEMENTO_SF80_TEST",
                    "guaranteedMementoLabel": "测试徽章",
                    "oneTierChoiceOnly": true
                  }
                }
                """.formatted(tier10Choices, tier35Choices);
    }

    private static String baseFrozenJson() {
        String t10Only = choice("c1_t10_sf_only", 10, "{\"BANDAGE\": 4}",
                slimefunChoice("c1_t10_sf_only", line("SLIMEFUN_ITEM", "BANDAGE", 4)));
        String t10Vanilla = choice("c1_t10_vanilla", 10, "{\"BREAD\": 16}", null);
        String t35Mix = choice("c1_t35_sf_mix", 35,
                "{\"BANDAGE\": 2, \"IRON_INGOT\": 12, \"PORTABLE_CRAFTER\": 1}",
                slimefunChoice("c1_t35_sf_mix", lines(
                        line("SLIMEFUN_ITEM", "BANDAGE", 2),
                        line("SLIMEFUN_ITEM", "PORTABLE_CRAFTER", 1),
                        line("VANILLA_MATERIAL", "IRON_INGOT", 12))));
        return frozenJson(String.join(", ", t10Only, t10Vanilla), t35Mix);
    }

    private static FrozenChapterRules rulesFor(String frozenJson) {
        return FrozenChapterRules.freeze(SEASON, 1, 1, 0, List.of(),
                        List.of(new GoalSpec("g_sf80", 1, true, "visit", 10, 100)), Map.of("COAL", 10))
                .withContentBindingUtf8("sf80-test-v1", "p3-sf80-test", frozenJson);
    }

    private static Path setupLedger(Path dir, String ledgerName) throws Exception {
        Files.createDirectories(dir);
        FrozenChapterRules c1 = rulesFor(baseFrozenJson());
        Path ledgerFile = dir.resolve(ledgerName);
        try (SeasonLedger sl = SeasonLedger.createNew(ledgerFile, SEASON, c1)) {
            check(sl.creditObservation(1, "g_sf80", P1, "sf80-e1", 5) == 5, "P1 credit accepted");
            check(sl.creditObservation(1, "g_sf80", P2, "sf80-e2", 1) == 1, "P2 credit accepted");
            check(sl.creditObservation(1, "g_sf80", P4, "sf80-e4", 3) == 3, "P4 credit accepted");
            check(sl.creditObservation(1, "g_sf80", P3, "sf80-e3", 1) == 1, "P3 credit accepted");
            check(sl.isChapterCompleted(1), "synthetic chapter settled");
        }
        return ledgerFile;
    }

    private static SlimefunChoiceContext contextFor(Path ledgerFile, UUID player, String choiceId) throws Exception {
        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerFile, SEASON)) {
            return new SlimefunChoiceDeliveryCoordinator(sl)
                    .previewChoice(1, player, choiceId)
                    .orElseThrow(() -> new AssertionError("fixture context missing: " + choiceId));
        }
    }

    private static SlimefunChoiceContext forgeOtherPlayerContext(SlimefunChoiceContext real) {
        List<RewardLine> lines = new ArrayList<>();
        for (EvidenceLine l : real.evidence().lines()) {
            lines.add(new RewardLine(l.kind(), l.id(), l.quantity()));
        }
        String forgedReceipt = SEASON + ":c" + real.chapterId() + ":" + P_OTHER + ":choice";
        SlimefunFrozenChoiceEvidence forgedEvidence = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                real.catalog(), real.approval(), real.settlement(),
                real.evidence().seasonId(), real.chapterId(), P_OTHER,
                forgedReceipt, real.choiceId(), lines);
        return new SlimefunChoiceContext(forgedReceipt, real.chapterId(), P_OTHER, real.tier(),
                real.choiceId(), real.settlement(), real.catalog(), real.approval(), forgedEvidence);
    }

    // ------------------------------------------------------------------
    // Pure test doubles (not real Bukkit/Slimefun proofs)
    // ------------------------------------------------------------------

    private static class FakeRuntime implements SlimefunNativePackageGateway.GatewayRuntime {
        UUID playerId;
        boolean mainThread = true;
        boolean online = true;
        boolean survival = true;
        boolean op = false;
        boolean dead = false;
        boolean authorized = true;
        ItemStack[] storage;
        int writes;
        int saves;
        boolean saveThrows;
        boolean setThrows;
        boolean corruptReadback;
        boolean throwReadback;

        FakeRuntime(UUID playerId, ItemStack[] storage) {
            this.playerId = playerId;
            this.storage = deepClone(storage);
        }

        @Override public Player player() { return null; }
        @Override public UUID playerId() { return playerId; }
        @Override public boolean mainThread() { return mainThread; }
        @Override public boolean online() { return online; }
        @Override public boolean survival() { return survival; }
        @Override public boolean op() { return op; }
        @Override public boolean dead() { return dead; }
        @Override public boolean isolatedAuthorized() { return authorized; }

        @Override public ItemStack[] storageContents() {
            if (throwReadback && writes > 0) throw new IllegalStateException("SIM_READBACK_THROW");
            if (corruptReadback && writes > 0) {
                ItemStack[] copy = deepClone(storage);
                if (copy.length > 0) copy[0] = new ItemStack(Material.STONE, 1);
                return copy;
            }
            return deepClone(storage);
        }

        @Override public void setStorageContents(ItemStack[] contents) {
            writes++;
            if (setThrows) throw new IllegalStateException("SIM_SET_THROW");
            this.storage = deepClone(contents);
        }

        @Override public void saveData() {
            saves++;
            if (saveThrows) throw new IllegalStateException("SIM_SAVE_THROW");
        }
    }

    private static final class FakePreparer implements SlimefunNativePackageGateway.PackagePreparer {
        int calls;
        boolean researchOk = true;
        boolean wrongStackId;
        boolean wrongStackQty;
        boolean wrongStackCount;
        boolean emptyStacks;
        boolean wrongTemplateOnSecond;
        boolean throwOnPrepare;

        @Override public PreparedPackage prepare(Player player, SlimefunChoiceContext ctx) {
            calls++;
            if (throwOnPrepare) throw new IllegalStateException("SIM_PREPARE_THROW");
            if (!researchOk) {
                GroupVerdict blocked = new GroupVerdict(false, DisplayState.BLOCKED, false,
                        SlimefunRewardFailure.NOT_RESEARCHED,
                        List.of(SlimefunRewardFailure.NOT_RESEARCHED), List.of(), 0);
                return new PreparedPackage(false, blocked, List.of(), SlimefunRewardFailure.NOT_RESEARCHED);
            }
            List<PreparedStack> stacks = new ArrayList<>();
            List<EvidenceLine> sfLines = ctx.evidence().slimefunLines();
            for (int i = 0; i < sfLines.size(); i++) {
                EvidenceLine line = sfLines.get(i);
                String id = wrongStackId && i == 0 ? "WRONG_SF_ID" : line.id();
                int qty = wrongStackQty && i == 0 ? line.quantity() + 1 : line.quantity();
                Material material = stackMaterial(i, wrongTemplateOnSecond && calls > 1);
                stacks.add(new PreparedStack(id, qty, new ItemStack(material, qty)));
            }
            if (wrongStackCount) {
                stacks.add(new PreparedStack("EXTRA_SF", 1, new ItemStack(Material.STICK, 1)));
            }
            if (emptyStacks) stacks.clear();
            return new PreparedPackage(true, okVerdict(ctx), stacks, null);
        }

        private static GroupVerdict okVerdict(SlimefunChoiceContext ctx) {
            List<CandidateVerdict> candidates = new ArrayList<>();
            for (EvidenceLine line : ctx.evidence().slimefunLines()) {
                candidates.add(new CandidateVerdict(line.id(), line.quantity(), 0,
                        DisplayState.ELIGIBLE, true, null, List.of(), null));
            }
            return new GroupVerdict(true, DisplayState.ELIGIBLE, true, null, List.of(),
                    candidates, candidates.size());
        }

        private static Material stackMaterial(int index, boolean wrongTemplate) {
            if (index == 0) return wrongTemplate ? Material.GOLD_INGOT : Material.PAPER;
            if (index == 1) return Material.BOOK;
            return Material.STICK;
        }
    }

    private static final class FakeVerifier implements SlimefunNativePackageGateway.CloneIdentityVerifier {
        boolean accept = true;
        int calls;

        @Override public boolean verify(String slimefunId, int quantity, ItemStack stack) {
            calls++;
            return accept && stack != null && !stack.getType().isAir() && stack.getAmount() == quantity;
        }
    }

    private static SlimefunNativePackageGateway newGateway(FakeRuntime runtime, FakePreparer preparer,
                                                           FakeVerifier verifier) {
        return new SlimefunNativePackageGateway(runtime, preparer, verifier);
    }

    private static ItemStack[] empty(int slots) {
        return new ItemStack[slots];
    }

    private static ItemStack[] filled(int slots, Material material) {
        ItemStack[] out = new ItemStack[slots];
        for (int i = 0; i < slots; i++) out[i] = new ItemStack(material, 64);
        return out;
    }

    private static ItemStack[] deepClone(ItemStack[] src) {
        ItemStack[] out = new ItemStack[src.length];
        for (int i = 0; i < src.length; i++) out[i] = src[i] == null ? null : src[i].clone();
        return out;
    }

    // ------------------------------------------------------------------
    // 1. Mixed package capacity precheck (full/tight/exact) + one full write success
    // ------------------------------------------------------------------

    private static void testMixedPackageFullSlotsAndSuccess(Path dir) throws Exception {
        Path ledger = setupLedger(dir, "mixed.ledger");
        SlimefunChoiceContext ctx = contextFor(ledger, P1, MIXED);
        check(ctx.evidence().slimefunLines().size() == 2, "fixture has two SF lines");
        check(ctx.evidence().lines().stream().filter(l -> l.kind() == LineKind.VANILLA_MATERIAL).count() == 1,
                "fixture has one exact vanilla line");

        FakePreparer preparer = new FakePreparer();
        FakeVerifier verifier = new FakeVerifier();

        FakeRuntime full = new FakeRuntime(P1, filled(3, Material.DIRT));
        Preparation fullPrep = newGateway(full, preparer, verifier).prepare(ctx);
        check(!fullPrep.prepared() && fullPrep.plan() == null, "full mixed inventory rejected");
        check(full.writes == 0 && full.saves == 0 && full.storage[0].getType() == Material.DIRT,
                "full inventory preflight writes nothing");

        FakeRuntime tight = new FakeRuntime(P1, new ItemStack[]{
                new ItemStack(Material.DIRT, 64), new ItemStack(Material.DIRT, 64), null});
        Preparation tightPrep = newGateway(tight, preparer, verifier).prepare(ctx);
        check(!tightPrep.prepared() && tightPrep.plan() == null, "mixed package needs 3 empty slots, not 1");
        check(tight.writes == 0 && tight.saves == 0, "insufficient mixed inventory writes nothing");

        FakeRuntime ok = new FakeRuntime(P1, empty(3));
        SlimefunNativePackageGateway gateway = newGateway(ok, preparer, verifier);
        int preparesBefore = preparer.calls;
        Preparation prep = gateway.prepare(ctx);
        check(prep.prepared() && prep.plan() != null && ctx.equals(prep.context()),
                "exact 3 empty slots prepared with exact real context");
        check(ok.writes == 0 && ok.saves == 0 && ok.storage[0] == null && ok.storage[1] == null && ok.storage[2] == null,
                "prepare stages pure clones and writes nothing");

        PackageResult result = gateway.commitOnce(prep.plan(), ctx);
        check(result == PackageResult.SAVED, "full mixed package committed and saved");
        check(ok.writes == 1 && ok.saves == 1, "exactly one setStorageContents + one saveData");
        check(preparer.calls == preparesBefore + 2, "prepare + commit second actual prepareGroup call");
        List<EvidenceLine> sfLines = ctx.evidence().slimefunLines();
        for (int i = 0; i < sfLines.size(); i++) {
            EvidenceLine line = sfLines.get(i);
            ItemStack expected = new ItemStack(FakePreparer.stackMaterial(i, false), line.quantity());
            check(SlimefunNativePackageGateway.strictStackEquals(ok.storage[i], expected),
                    "staged SF clone exact at slot " + i);
        }
        check(SlimefunNativePackageGateway.strictStackEquals(ok.storage[sfLines.size()],
                        new ItemStack(Material.IRON_INGOT, 12)),
                "staged exact vanilla line at final slot");

        PackageResult reuse = gateway.commitOnce(prep.plan(), ctx);
        check(reuse != PackageResult.SAVED && reuse == PackageResult.UNCERTAIN,
                "temporary plan is single-use and cannot be reused");
        check(ok.writes == 1 && ok.saves == 1, "reused plan does not write/save again");
    }

    // ------------------------------------------------------------------
    // 2. Prepare failure branches, wrong research/template, coordinator no-lock preflight
    // ------------------------------------------------------------------

    private static void testPrepareFailureBranchesAndWrongResearch(Path dir) throws Exception {
        Path ledger = setupLedger(dir, "failure.ledger");
        SlimefunChoiceContext ctx = contextFor(ledger, P1, MIXED);

        checkPrepareRejected(ctx, new FakeRuntime(P1, empty(4)) {{ mainThread = false; }},
                "non-main-thread rejected");
        checkPrepareRejected(ctx, new FakeRuntime(P1, empty(4)) {{ online = false; }},
                "offline player rejected");
        checkPrepareRejected(ctx, new FakeRuntime(P1, empty(4)) {{ survival = false; }},
                "non-survival player rejected");
        checkPrepareRejected(ctx, new FakeRuntime(P1, empty(4)) {{ op = true; }},
                "OP player rejected");
        checkPrepareRejected(ctx, new FakeRuntime(P1, empty(4)) {{ dead = true; }},
                "dead player rejected");
        checkPrepareRejected(ctx, new FakeRuntime(P1, empty(4)) {{ authorized = false; }},
                "non-isolated/unauthorized player rejected");
        checkPrepareRejected(ctx, new FakeRuntime(P_OTHER, empty(4)),
                "wrong player identity rejected");

        FakeRuntime rt = new FakeRuntime(P1, empty(4));
        FakePreparer preparer = new FakePreparer();
        FakeVerifier verifier = new FakeVerifier();
        SlimefunNativePackageGateway gateway = newGateway(rt, preparer, verifier);

        preparer.researchOk = false;
        Preparation wrongResearch = gateway.prepare(ctx);
        check(!wrongResearch.prepared() && wrongResearch.plan() == null, "wrong personal research rejected");
        check(rt.writes == 0 && rt.saves == 0, "wrong research writes nothing");
        preparer.researchOk = true;

        preparer.throwOnPrepare = true;
        check(!gateway.prepare(ctx).prepared() && rt.writes == 0, "prepare exception fails closed");
        preparer.throwOnPrepare = false;

        preparer.wrongStackId = true;
        check(!gateway.prepare(ctx).prepared() && rt.writes == 0, "wrong SF clone id rejected");
        preparer.wrongStackId = false;

        preparer.wrongStackQty = true;
        check(!gateway.prepare(ctx).prepared() && rt.writes == 0, "wrong SF clone quantity rejected");
        preparer.wrongStackQty = false;

        preparer.wrongStackCount = true;
        check(!gateway.prepare(ctx).prepared() && rt.writes == 0, "extra SF clone stack rejected");
        preparer.wrongStackCount = false;

        preparer.emptyStacks = true;
        check(!gateway.prepare(ctx).prepared() && rt.writes == 0, "missing SF clone stack rejected");
        preparer.emptyStacks = false;

        verifier.accept = false;
        check(!gateway.prepare(ctx).prepared() && rt.writes == 0, "wrong current template/identity rejected");
        verifier.accept = true;

        // Coordinator-level preflight failure must leave the real receipt AVAILABLE/unlocked/no evidence.
        preparer.researchOk = false;
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, SEASON)) {
            SlimefunChoiceDeliveryCoordinator coord = new SlimefunChoiceDeliveryCoordinator(sl);
            ClaimOutcome rejected = coord.claimSlimefunChoice(1, P1, MIXED, gateway);
            checkOutcome(rejected, ClaimCode.PREFLIGHT_FAILED, "wrong research coordinator preflight failed");
            PersistedChoiceReceipt rec = sl.choiceReceipt(1, P1).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.lockedChoiceId() == null
                            && rec.slimefunEvidence().isEmpty(),
                    "preflight failure does not lock or reserve the receipt");
            check(rt.writes == 0 && rt.saves == 0, "preflight failure writes nothing");
            preparer.researchOk = true;
            ClaimOutcome recovered = coord.claimSlimefunChoice(1, P1, MIXED, gateway);
            checkOutcome(recovered, ClaimCode.COMPLETED, "same receipt succeeds once after fixing preflight");
            check(rt.writes == 1 && rt.saves == 1, "recovered claim writes full package once");
        }
    }

    private static void checkPrepareRejected(SlimefunChoiceContext ctx, FakeRuntime runtime, String msg) {
        FakePreparer preparer = new FakePreparer();
        FakeVerifier verifier = new FakeVerifier();
        Preparation prep = newGateway(runtime, preparer, verifier).prepare(ctx);
        check(!prep.prepared() && prep.plan() == null, msg);
        check(preparer.calls == 0, msg + ": rejected before live prepare");
        check(runtime.writes == 0 && runtime.saves == 0, msg + ": zero inventory writes");
    }

    // ------------------------------------------------------------------
    // 3. commitOnce rechecks: context binding, player state, storage snapshot, second prepareGroup
    // ------------------------------------------------------------------

    private static void testCommitRecheckRejectsChanges(Path dir) throws Exception {
        Path ledger = setupLedger(dir, "recheck.ledger");
        SlimefunChoiceContext ctx = contextFor(ledger, P1, MIXED);

        FakeRuntime storageChanged = new FakeRuntime(P1, empty(4));
        FakePreparer p1 = new FakePreparer();
        SlimefunNativePackageGateway g1 = newGateway(storageChanged, p1, new FakeVerifier());
        Preparation plan1 = g1.prepare(ctx);
        check(plan1.prepared(), "baseline plan prepared");
        storageChanged.storage[0] = new ItemStack(Material.DIRT, 1);
        check(g1.commitOnce(plan1.plan(), ctx) == PackageResult.NOT_WRITTEN
                        && storageChanged.writes == 0 && storageChanged.saves == 0,
                "storage changed since snapshot -> NOT_WRITTEN, no save");

        checkCommitRejectedAfterMutation(ctx, r -> r.online = false, "offline before commit");
        checkCommitRejectedAfterMutation(ctx, r -> r.survival = false, "non-survival before commit");
        checkCommitRejectedAfterMutation(ctx, r -> r.op = true, "OP before commit");
        checkCommitRejectedAfterMutation(ctx, r -> r.dead = true, "dead before commit");
        checkCommitRejectedAfterMutation(ctx, r -> r.authorized = false, "unauthorized before commit");
        checkCommitRejectedAfterMutation(ctx, r -> r.playerId = P_OTHER, "wrong player before commit");

        FakeRuntime wrongCtxRuntime = new FakeRuntime(P1, empty(4));
        SlimefunNativePackageGateway wrongCtxGateway = newGateway(wrongCtxRuntime, new FakePreparer(), new FakeVerifier());
        Preparation wrongCtxPlan = wrongCtxGateway.prepare(ctx);
        check(wrongCtxPlan.prepared(), "plan for wrong-context binding prepared");
        check(wrongCtxGateway.commitOnce(wrongCtxPlan.plan(), forgeOtherPlayerContext(ctx)) == PackageResult.NOT_WRITTEN
                        && wrongCtxRuntime.writes == 0 && wrongCtxRuntime.saves == 0,
                "mismatched reserved context rejected before write");

        FakeRuntime secondResearchRuntime = new FakeRuntime(P1, empty(4));
        FakePreparer secondResearchPreparer = new FakePreparer();
        SlimefunNativePackageGateway secondResearchGateway = newGateway(
                secondResearchRuntime, secondResearchPreparer, new FakeVerifier());
        Preparation secondResearchPlan = secondResearchGateway.prepare(ctx);
        check(secondResearchPlan.prepared(), "plan for second research recheck prepared");
        secondResearchPreparer.researchOk = false;
        check(secondResearchGateway.commitOnce(secondResearchPlan.plan(), ctx) == PackageResult.NOT_WRITTEN
                        && secondResearchRuntime.writes == 0 && secondResearchRuntime.saves == 0,
                "second prepareGroup research failure rejects before write");

        FakeRuntime secondTemplateRuntime = new FakeRuntime(P1, empty(4));
        FakePreparer secondTemplatePreparer = new FakePreparer();
        SlimefunNativePackageGateway secondTemplateGateway = newGateway(
                secondTemplateRuntime, secondTemplatePreparer, new FakeVerifier());
        Preparation secondTemplatePlan = secondTemplateGateway.prepare(ctx);
        check(secondTemplatePlan.prepared(), "plan for second template recheck prepared");
        secondTemplatePreparer.wrongTemplateOnSecond = true;
        check(secondTemplateGateway.commitOnce(secondTemplatePlan.plan(), ctx) == PackageResult.NOT_WRITTEN
                        && secondTemplateRuntime.writes == 0 && secondTemplateRuntime.saves == 0,
                "second prepareGroup template/PDC clone mismatch rejects before write");
    }

    private static void checkCommitRejectedAfterMutation(
            SlimefunChoiceContext ctx, java.util.function.Consumer<FakeRuntime> mutation, String msg) {
        FakeRuntime rt = new FakeRuntime(P1, empty(4));
        FakePreparer preparer = new FakePreparer();
        SlimefunNativePackageGateway gateway = newGateway(rt, preparer, new FakeVerifier());
        Preparation prep = gateway.prepare(ctx);
        check(prep.prepared(), msg + ": plan prepared");
        int preparesBefore = preparer.calls;
        mutation.accept(rt);
        check(gateway.commitOnce(prep.plan(), ctx) == PackageResult.NOT_WRITTEN, msg + ": rejected before write");
        check(rt.writes == 0 && rt.saves == 0 && preparer.calls == preparesBefore,
                msg + ": zero writes/saves and second prepareGroup not reached");
    }

    // ------------------------------------------------------------------
    // 4. Write/save/readback uncertainty -> UNCERTAIN, no retry; plan reuse rejected
    // ------------------------------------------------------------------

    private static void testWriteSaveReadbackUncertain(Path dir) throws Exception {
        Path ledger = setupLedger(dir, "uncertain.ledger");
        SlimefunChoiceContext ctx = contextFor(ledger, P1, MIXED);

        FakeRuntime saveThrow = new FakeRuntime(P1, empty(4));
        saveThrow.saveThrows = true;
        FakePreparer p1 = new FakePreparer();
        SlimefunNativePackageGateway g1 = newGateway(saveThrow, p1, new FakeVerifier());
        Preparation plan1 = g1.prepare(ctx);
        check(plan1.prepared(), "save-throw plan prepared");
        check(g1.commitOnce(plan1.plan(), ctx) == PackageResult.UNCERTAIN, "saveData throw -> UNCERTAIN");
        check(saveThrow.writes == 1 && saveThrow.saves == 1, "one write attempt and one save attempt");
        check(g1.commitOnce(plan1.plan(), ctx) == PackageResult.UNCERTAIN
                        && saveThrow.writes == 1 && saveThrow.saves == 1,
                "uncertain plan never auto-retries or reuses");

        FakeRuntime setThrow = new FakeRuntime(P1, empty(4));
        setThrow.setThrows = true;
        SlimefunNativePackageGateway g2 = newGateway(setThrow, new FakePreparer(), new FakeVerifier());
        Preparation plan2 = g2.prepare(ctx);
        check(plan2.prepared(), "set-throw plan prepared");
        check(g2.commitOnce(plan2.plan(), ctx) == PackageResult.UNCERTAIN, "setStorageContents throw -> UNCERTAIN");
        check(setThrow.writes == 1 && setThrow.saves == 0, "set throw never calls saveData");

        FakeRuntime badReadback = new FakeRuntime(P1, empty(4));
        badReadback.corruptReadback = true;
        SlimefunNativePackageGateway g3 = newGateway(badReadback, new FakePreparer(), new FakeVerifier());
        Preparation plan3 = g3.prepare(ctx);
        check(plan3.prepared(), "corrupt-readback plan prepared");
        check(g3.commitOnce(plan3.plan(), ctx) == PackageResult.UNCERTAIN,
                "readback mismatch after save -> UNCERTAIN");
        check(badReadback.writes == 1 && badReadback.saves == 1, "corrupt readback still one write/save only");

        FakeRuntime readThrow = new FakeRuntime(P1, empty(4));
        readThrow.throwReadback = true;
        SlimefunNativePackageGateway g4 = newGateway(readThrow, new FakePreparer(), new FakeVerifier());
        Preparation plan4 = g4.prepare(ctx);
        check(plan4.prepared(), "read-throw plan prepared");
        check(g4.commitOnce(plan4.plan(), ctx) == PackageResult.UNCERTAIN, "readback exception -> UNCERTAIN");
        check(readThrow.writes == 1 && readThrow.saves == 1, "readback exception still one write/save only");
    }

    // ------------------------------------------------------------------
    // 5. End-to-end coordinator success, duplicate refusal, cold restart + existing reconcile
    // ------------------------------------------------------------------

    private static void testCoordinatorSuccessDuplicateAndColdRestartReconcile(Path dir) throws Exception {
        Path okLedger = setupLedger(dir.resolve("ok"), "mixed.ledger");
        SlimefunFrozenChoiceEvidence expectedEvidence = contextFor(okLedger, P1, MIXED).evidence();
        try (SeasonLedger sl = SeasonLedger.openExisting(okLedger, SEASON)) {
            SlimefunChoiceDeliveryCoordinator coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeRuntime rt = new FakeRuntime(P1, empty(4));
            FakePreparer preparer = new FakePreparer();
            SlimefunNativePackageGateway gateway = newGateway(rt, preparer, new FakeVerifier());

            ClaimOutcome out = coord.claimSlimefunChoice(1, P1, MIXED, gateway);
            checkOutcome(out, ClaimCode.COMPLETED, "mixed frozen SF choice completes");
            check(rt.writes == 1 && rt.saves == 1 && preparer.calls == 2,
                    "single prepare + single commit with second live prepareGroup");
            PersistedChoiceReceipt done = sl.choiceReceipt(1, P1).orElseThrow();
            check(done.status() == ReceiptStatus.DONE
                            && MIXED.equals(done.lockedChoiceId())
                            && done.materialEffectStatus() == ChildEffectStatus.DONE
                            && done.entitlementEffectStatus() == ChildEffectStatus.NONE
                            && done.slimefunEvidence().isPresent()
                            && done.slimefunEvidence().get().equals(expectedEvidence),
                    "DONE receipt preserves exact frozen evidence and material-only child");

            int callsBefore = preparer.calls;
            ClaimOutcome duplicate = coord.claimSlimefunChoice(1, P1, MIXED, gateway);
            checkOutcome(duplicate, ClaimCode.NOT_AVAILABLE, "duplicate claim after DONE refused");
            check(preparer.calls == callsBefore && rt.writes == 1 && rt.saves == 1,
                    "duplicate claim never reaches gateway or inventory");
        }

        // Cold restart after saveData uncertainty: ledger stays IN_FLIGHT, repeat refused, reconcile reused.
        Path coldDir = dir.resolve("cold");
        Path coldLedger = setupLedger(coldDir, "cold.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(coldLedger, SEASON)) {
            SlimefunChoiceDeliveryCoordinator coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeRuntime rt = new FakeRuntime(P1, empty(4));
            rt.saveThrows = true;
            FakePreparer preparer = new FakePreparer();
            SlimefunNativePackageGateway gateway = newGateway(rt, preparer, new FakeVerifier());

            ClaimOutcome uncertain = coord.claimSlimefunChoice(1, P1, MIXED, gateway);
            checkOutcome(uncertain, ClaimCode.UNCERTAIN_IN_FLIGHT, "save uncertainty keeps IN_FLIGHT");
            check(rt.writes == 1 && rt.saves == 1, "uncertain save still only one write/save attempt");
            PersistedChoiceReceipt inFlight = sl.choiceReceipt(1, P1).orElseThrow();
            check(inFlight.status() == ReceiptStatus.IN_FLIGHT
                            && MIXED.equals(inFlight.lockedChoiceId())
                            && inFlight.materialEffectStatus() == ChildEffectStatus.PENDING
                            && inFlight.entitlementEffectStatus() == ChildEffectStatus.NONE
                            && inFlight.slimefunEvidence().isPresent(),
                    "IN_FLIGHT retains lock/PENDING/NONE/exact evidence");
        }

        try (SeasonLedger sl = SeasonLedger.openExisting(coldLedger, SEASON);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(coldDir.resolve("acct.ledger"))) {
            SlimefunChoiceDeliveryCoordinator coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeRuntime rt = new FakeRuntime(P1, empty(4)); // operator later verifies NOT_DELIVERED and resets fixture
            FakePreparer preparer = new FakePreparer();
            SlimefunNativePackageGateway gateway = newGateway(rt, preparer, new FakeVerifier());

            ClaimOutcome coldRepeat = coord.claimSlimefunChoice(1, P1, MIXED, gateway);
            checkOutcome(coldRepeat, ClaimCode.NOT_AVAILABLE, "cold restart IN_FLIGHT repeat refused");
            check(preparer.calls == 0 && rt.writes == 0 && rt.saves == 0,
                    "cold restart repeat never auto-retries or infers from inventory");

            TypedRewardCoordinator reconcile = new TypedRewardCoordinator(sl, acct, new DeliveryGateway() {
                @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return false; }
                @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return false; }
                @Override public void savePlayerData(UUID player) {}
            });
            var unknown = reconcile.reconcileInFlightChoice(1, P1, MaterialReconcileVerdict.UNKNOWN);
            check(unknown.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT
                            && sl.choiceReceipt(1, P1).orElseThrow().status() == ReceiptStatus.IN_FLIGHT,
                    "explicit UNKNOWN keeps SF receipt IN_FLIGHT");
            check(preparer.calls == 0 && rt.writes == 0, "UNKNOWN reconcile touches no gateway/inventory");

            var notDelivered = reconcile.reconcileInFlightChoice(1, P1, MaterialReconcileVerdict.NOT_DELIVERED);
            check(notDelivered.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT,
                    "NOT_DELIVERED returns parent to AVAILABLE via existing reconcile");
            PersistedChoiceReceipt reopened = sl.choiceReceipt(1, P1).orElseThrow();
            check(reopened.status() == ReceiptStatus.AVAILABLE
                            && MIXED.equals(reopened.lockedChoiceId())
                            && reopened.materialEffectStatus() == ChildEffectStatus.PENDING
                            && reopened.entitlementEffectStatus() == ChildEffectStatus.NONE
                            && reopened.slimefunEvidence().isPresent(),
                    "reopened SF receipt preserves lock/evidence/PENDING/NONE");

            int callsBeforeWrong = preparer.calls;
            checkOutcome(coord.claimSlimefunChoice(1, P1, "c1_t10_vanilla", gateway),
                    ClaimCode.INVALID_OR_LOCKED_CHOICE, "reopened SF receipt rejects another choice");
            check(preparer.calls == callsBeforeWrong && rt.writes == 0,
                    "wrong reopened choice never reaches gateway");

            ClaimOutcome retry = coord.claimSlimefunChoice(1, P1, MIXED, gateway);
            checkOutcome(retry, ClaimCode.COMPLETED, "same locked choice succeeds once after explicit reopen");
            check(rt.writes == 1 && rt.saves == 1, "reopened claim writes/saves exactly once");
            check(sl.choiceReceipt(1, P1).orElseThrow().status() == ReceiptStatus.DONE,
                    "reopened claim ends DONE");
        }

        // Explicit DELIVERED cold reconciliation also ends DONE without any gateway/inventory write.
        Path deliveredDir = dir.resolve("delivered");
        Path deliveredLedger = setupLedger(deliveredDir, "delivered.ledger");
        try (SeasonLedger sl = SeasonLedger.openExisting(deliveredLedger, SEASON)) {
            SlimefunChoiceDeliveryCoordinator coord = new SlimefunChoiceDeliveryCoordinator(sl);
            FakeRuntime rt = new FakeRuntime(P1, empty(4));
            rt.saveThrows = true;
            SlimefunNativePackageGateway gateway = newGateway(rt, new FakePreparer(), new FakeVerifier());
            checkOutcome(coord.claimSlimefunChoice(1, P1, MIXED, gateway),
                    ClaimCode.UNCERTAIN_IN_FLIGHT, "delivered fixture starts IN_FLIGHT");
        }
        try (SeasonLedger sl = SeasonLedger.openExisting(deliveredLedger, SEASON);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(deliveredDir.resolve("acct.ledger"))) {
            TypedRewardCoordinator reconcile = new TypedRewardCoordinator(sl, acct, new DeliveryGateway() {
                @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return false; }
                @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return false; }
                @Override public void savePlayerData(UUID player) {}
            });
            var delivered = reconcile.reconcileInFlightChoice(1, P1, MaterialReconcileVerdict.DELIVERED);
            check(delivered.code() == ChoiceClaimCode.COMPLETED
                            && sl.choiceReceipt(1, P1).orElseThrow().status() == ReceiptStatus.DONE,
                    "explicit DELIVERED reconciles SF receipt to DONE");
            check(sl.choiceReceipt(1, P1).orElseThrow().slimefunEvidence().isPresent(),
                    "DELIVERED keeps exact SF evidence");
            FakeRuntime noWrite = new FakeRuntime(P1, empty(4));
            SlimefunNativePackageGateway gateway = newGateway(noWrite, new FakePreparer(), new FakeVerifier());
            checkOutcome(new SlimefunChoiceDeliveryCoordinator(sl).claimSlimefunChoice(1, P1, MIXED, gateway),
                    ClaimCode.NOT_AVAILABLE, "DELIVERED receipt cannot be claimed again");
            check(noWrite.writes == 0 && noWrite.saves == 0, "DELIVERED reconcile/repeat writes nothing");
        }
    }

    // ------------------------------------------------------------------
    // 6. Pure routing helper: legacy vanilla/TPA/stubs vs frozen/unknown SF
    // ------------------------------------------------------------------

    private static void testRoutingHelperSeparatesLegacyAndSf(Path dir) throws Exception {
        ClassifiedRewardPayload oldVanilla =
                TypedChapterRewardModels.classifyRewardMap(Map.of("BREAD", 16));
        ClassifiedRewardPayload oldTpa =
                TypedChapterRewardModels.classifyRewardMap(Map.of("TPA_COOLDOWN_COUPON", 2, "IRON_INGOT", 8));
        ClassifiedRewardPayload sfMix =
                TypedChapterRewardModels.classifyRewardMap(Map.of("PORTABLE_CRAFTER", 1, "IRON_INGOT", 8));
        ClassifiedRewardPayload unknownSf =
                TypedChapterRewardModels.classifyRewardMap(Map.of("UNKNOWN_SF_ITEM", 1));
        ClassifiedRewardPayload stub =
                TypedChapterRewardModels.classifyRewardMap(Map.of("PET_STUB", 1));

        check(!NativeTypedRewardService.shouldRouteChoiceToSlimefun(false, null, oldVanilla),
                "legacy vanilla option stays on legacy path");
        check(!NativeTypedRewardService.shouldRouteChoiceToSlimefun(false, null, oldTpa),
                "legacy TPA+vanilla option stays on legacy path");
        check(NativeTypedRewardService.shouldRouteChoiceToSlimefun(false, null, sfMix),
                "frozen SF raw key routes to SF even without preview");
        check(NativeTypedRewardService.shouldRouteChoiceToSlimefun(false, null, unknownSf),
                "unknown SF-like raw key routes to SF and cannot fall back to legacy");
        check(!NativeTypedRewardService.shouldRouteChoiceToSlimefun(false, null, stub),
                "unresolved typed stub remains on legacy reject path");
        check(NativeTypedRewardService.shouldRouteChoiceToSlimefun(true, null, oldVanilla),
                "real preview present always routes to SF");

        Path ledger = setupLedger(dir, "routing.ledger");
        SlimefunChoiceContext ctx = contextFor(ledger, P1, MIXED);
        PersistedChoiceReceipt withEvidence = new PersistedChoiceReceipt(
                ctx.receiptId(), 1, P1, ctx.tier(), ReceiptStatus.AVAILABLE, null,
                Map.of(), ChildEffectStatus.NONE, ChildEffectStatus.NONE, Optional.of(ctx.evidence()));
        check(NativeTypedRewardService.shouldRouteChoiceToSlimefun(false, withEvidence, oldVanilla),
                "receipt carrying SF evidence never falls back to legacy");
        check(NativeTypedRewardService.shouldRouteChoiceToSlimefun(false, withEvidence, stub),
                "SF evidence receipt remains SF even if payload looks like a stub");
    }
}
