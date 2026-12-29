package io.wasteland.progression;

import io.wasteland.progression.api.AccountEntitlementService;
import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1JsonLoader;
import io.wasteland.progression.era1.Era1Models;
import io.wasteland.progression.fullseason.FullSeasonCompiler;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels;
import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveOutcome;
import io.wasteland.progression.season.AttachedBonusRewardCoordinator;
import io.wasteland.progression.season.AttachedBonusRewardCoordinator.BonusClaimCode;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.DeliveryGateway;
import io.wasteland.progression.season.TypedChapterRewardModels;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenAttachedEntitlements;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenChapterRewardSpec;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedBonusReceipt;
import io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;
import io.wasteland.progression.season.TypedChapterRewardModels.TierQualification;
import io.wasteland.progression.season.TypedRewardCoordinator;
import io.wasteland.progression.season.TypedRewardCoordinator.ChoiceClaimCode;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Task-37 (P3-C) dedicated pure-Java verification suite: tier-attached TPA coupons ("贡献额外赠券").
 *
 * Coverage:
 * 1. New data compliance (schema-2 16-chapter + Era I C1-C4): exact 9/18 attached entitlements,
 *    all legacy TPA choice options removed from new data, remaining options preserved, old frozen
 *    data files untouched and old frozen hashes still reproduced (candidate-era1-manifest.json).
 * 2. Frozen attached-entitlement parser fail-closed (qty / kind / multi-grant / negative rejection).
 * 3. Real synthetic new-season settlement: exact rational boundaries 9.999 / 10 / 34.999 / 35,
 *    TIER_35 single 18 with no stacking, different accounts different contributions, and at least
 *    one real shared-defense contribution split (creditSharedDefenseContribution) exact value.
 * 4. Claim lifecycle: idempotent duplicate claim, cold restart, SeasonLedger DONE commit fault
 *    recovery, AccountEntitlementLedger grant fault recovery, begin-claim fault recovery,
 *    no double-grant after recovery, balance confirmed via AccountEntitlementService read/consume.
 * 5. Legacy / negative: old frozen content has zero bonus receipts, old choice flow unchanged,
 *    zero-score / unauthorized player refused, inventory space irrelevant, old ledger reopens,
 *    tampered bonus receipt (valid checksum but wrong tier/qty) fails closed as CORRUPT.
 */
public final class SeasonP3CTpaAttachedBonusTest {

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static UUID U(int n) {
        return UUID.fromString(String.format("00000037-0000-4000-8000-%012d", n));
    }

    private static final UUID P1 = U(1);
    private static final UUID P2 = U(2);
    private static final UUID P3 = U(3);
    private static final UUID P4 = U(4);
    private static final UUID P5 = U(5);
    private static final UUID P6 = U(6);
    private static final UUID P7 = U(7);

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Path.of(args[0]);
        Path oldEra1Json = Path.of(args[1]);
        Path newEra1Json = Path.of(args[2]);
        Path oldFullJson = Path.of(args[3]);
        Path newFullJson = Path.of(args[4]);
        Path candidateManifest = Path.of(args[5]);
        legacyEra1Path = oldEra1Json.toString();
        Files.createDirectories(tmpRoot);

        // Snapshot frozen baseline bytes BEFORE any generation (must never change).
        byte[] oldEra1Before = Files.readAllBytes(oldEra1Json);
        byte[] oldFullBefore = Files.readAllBytes(oldFullJson);

        // Deterministically derive the two new reference data files from the untouched baselines.
        Season37AttachedTpaDataGenerator.writeCandidate(oldEra1Json, newEra1Json);
        Season37AttachedTpaDataGenerator.writeFullSeasonCandidate(oldFullJson, newFullJson);

        check(Arrays.equals(oldEra1Before, Files.readAllBytes(oldEra1Json)),
                "old resources/era1-content.json bytes unchanged after generation");
        check(Arrays.equals(oldFullBefore, Files.readAllBytes(oldFullJson)),
                "old reference/full-season-candidate.json bytes unchanged after generation");

        testNewDataComplianceAndOldFrozenHashes(oldEra1Json, newEra1Json, oldFullJson, newFullJson, candidateManifest);
        testFrozenAttachedParserFailClosed(oldFullJson, newFullJson, oldEra1Json);
        testSettlementBoundariesSharedSplitAndCoexist(tmpRoot.resolve("settle"));
        testClaimLifecycleFaultsRestartAndService(tmpRoot.resolve("claim"));
        testTamperFailClosed(tmpRoot.resolve("tamper"));

        System.out.println("P3C_TPA_ATTACHED_BONUS_TESTS_OK assertions=" + assertions);
    }

    // ------------------------------------------------------------------ 1. data compliance

    private static void testNewDataComplianceAndOldFrozenHashes(
            Path oldEra1Json, Path newEra1Json, Path oldFullJson, Path newFullJson, Path candidateManifest) throws Exception {
        // 1a. old frozen hashes reproduced from untouched resources/era1-content.json
        Era1Models.Era1Manifest oldM = Era1JsonLoader.load(oldEra1Json);
        Era1Models.CompiledEra1Bundle oldB = Era1Compiler.compile(oldM);
        Map<String, Object> manifestRoot = FullSeasonJson.readObjectFile(candidateManifest);
        List<?> recorded = (List<?>) manifestRoot.get("chapters");
        check(recorded.size() == 4, "candidate-era1-manifest records 4 chapters");
        int seq = 0;
        for (Object o : recorded) {
            @SuppressWarnings("unchecked")
            Map<String, Object> rec = (Map<String, Object>) o;
            int chId = ((FullSeasonJson.Num) rec.get("chapterId")).value().intValue();
            String expectedSig = (String) rec.get("contentSignature");
            String expectedCombined = (String) rec.get("combinedBindingHash");
            int expectedBytes = ((FullSeasonJson.Num) rec.get("frozenContentBytes")).value().intValue();
            var bundle = oldB.chapters().get(chId);
            check(bundle != null, "old Era1 C" + chId + " compiled");
            check(expectedSig.equals(bundle.contentSignature()),
                    "old frozen contentSignature preserved for C" + chId);
            check(expectedCombined.equals(bundle.combinedBindingHash()),
                    "old frozen combinedBindingHash preserved for C" + chId);
            check(expectedBytes == bundle.frozenRules().contentBinding().payloadByteLength(),
                    "old frozenContentBytes preserved for C" + chId);
            check(oldM.chapters().get(seq).rewardDefinition().tier10AttachedEntitlements().isEmpty()
                            && oldM.chapters().get(seq).rewardDefinition().tier35AttachedEntitlements().isEmpty(),
                    "old Era1 C" + chId + " defaults to no attached entitlements");
            seq++;
        }

        // 1b. new Era I candidate compliance
        Era1Models.Era1Manifest newM = Era1JsonLoader.load(newEra1Json);
        check("p3-b1-rev3-tpa-attached-37".equals(newM.manifestVersion()), "new Era1 manifestVersion");
        check(newM.chapters().size() == 4, "new Era1 candidate has 4 chapters");
        Era1Models.CompiledEra1Bundle newB = Era1Compiler.compile(newM);
        check(!newB.report().hasBlockerCode("INVALID_ATTACHED_ENTITLEMENTS"),
                "new Era1 candidate has no attached-entitlement blocker");
        check(newB.report().blockers().size() == oldB.report().blockers().size(),
                "new Era1 candidate introduces no new blockers relative to frozen baseline");
        for (int i = 0; i < 4; i++) {
            var oldCh = oldM.chapters().get(i);
            var newCh = newM.chapters().get(i);
            var nrd = newCh.rewardDefinition();
            check(nrd.tier10AttachedEntitlements().equals(Map.of("TPA_COOLDOWN_COUPON", 9)),
                    "new Era1 C" + newCh.chapterId() + " tier10 attached exactly 9 TPA");
            check(nrd.tier35AttachedEntitlements().equals(Map.of("TPA_COOLDOWN_COUPON", 18)),
                    "new Era1 C" + newCh.chapterId() + " tier35 attached exactly 18 TPA");
            for (var opt : nrd.tier10Choices()) {
                check(!opt.rewards().containsKey("TPA_COOLDOWN_COUPON"),
                        "new Era1 C" + newCh.chapterId() + " tier10 has no TPA choice: " + opt.choiceId());
            }
            for (var opt : nrd.tier35Choices()) {
                check(!opt.rewards().containsKey("TPA_COOLDOWN_COUPON"),
                        "new Era1 C" + newCh.chapterId() + " tier35 has no TPA choice: " + opt.choiceId());
            }
            check(nrd.tier10Choices().size() >= 2 && nrd.tier35Choices().size() >= 2,
                    "new Era1 C" + newCh.chapterId() + " keeps balanced >=2 options per tier");
            // every non-TPA legacy option preserved identically
            Map<String, Era1Models.RewardChoiceOption> newT10 = new HashMap<>();
            Map<String, Era1Models.RewardChoiceOption> newT35 = new HashMap<>();
            for (var o : nrd.tier10Choices()) newT10.put(o.choiceId(), o);
            for (var o : nrd.tier35Choices()) newT35.put(o.choiceId(), o);
            for (var o : oldCh.rewardDefinition().tier10Choices()) {
                if (o.rewards().containsKey("TPA_COOLDOWN_COUPON")) continue;
                check(newT10.containsKey(o.choiceId()) && newT10.get(o.choiceId()).rewards().equals(o.rewards()),
                        "old non-TPA tier10 option preserved: " + o.choiceId());
            }
            for (var o : oldCh.rewardDefinition().tier35Choices()) {
                if (o.rewards().containsKey("TPA_COOLDOWN_COUPON")) continue;
                check(newT35.containsKey(o.choiceId()) && newT35.get(o.choiceId()).rewards().equals(o.rewards()),
                        "old non-TPA tier35 option preserved: " + o.choiceId());
            }
            check(!newB.contentSignatureFor(newCh.chapterId()).equals(oldB.contentSignatureFor(newCh.chapterId())),
                    "new Era1 C" + newCh.chapterId() + " gets new content signature (not reusing old frozen hash)");
        }

        // 1c. old full-season baseline unchanged & no attached fields
        String oldFullText = Files.readString(oldFullJson, StandardCharsets.UTF_8);
        check(oldFullText.contains("\"c1_t10_tpa\""), "old full-season baseline still has legacy TPA choice (untouched)");
        check(!oldFullText.contains("tier10AttachedEntitlements"), "old full-season baseline has no attached fields");
        FullSeasonModels.FullSeasonManifest oldFs = FullSeasonLoader.load(oldFullJson);
        FullSeasonModels.CompileResult oldFsResult = FullSeasonCompiler.compile(oldFs);
        for (var ch : oldFs.chapters()) {
            Map<String, Object> rd = ch.rewardDefinition();
            check(!rd.containsKey("tier10AttachedEntitlements") && !rd.containsKey("tier35AttachedEntitlements"),
                    "old full-season C" + ch.chapterId() + " has no attached field (defaults no bonus)");
        }

        // 1d. new full-season 16-chapter candidate compliance
        FullSeasonModels.FullSeasonManifest newFs = FullSeasonLoader.load(newFullJson);
        check("p3_full_season_tpa_attached_37".equals(newFs.seasonId()), "new full-season seasonId");
        check(newFs.chapters().size() == 16, "new full-season candidate has 16 chapters");
        FullSeasonModels.CompileResult newFsResult = FullSeasonCompiler.compile(newFs);
        check(newFsResult.structuralDefects().isEmpty(),
                "new full-season candidate has zero structural defects: " + newFsResult.structuralDefects());
        check(!newFsResult.hasBlockerCode("INVALID_ATTACHED_ENTITLEMENTS"),
                "new full-season candidate has no attached-entitlement blocker");
        check(newFsResult.pendingNativeOperatorKinds().equals(oldFsResult.pendingNativeOperatorKinds()),
                "new full-season pending-native operator kinds unchanged");
        for (var ch : newFs.chapters()) {
            Map<String, Object> rd = ch.rewardDefinition();
            check(FullSeasonJson.optIntMap(rd, "tier10AttachedEntitlements", "rd")
                            .equals(Map.of("TPA_COOLDOWN_COUPON", 9)),
                    "new full-season C" + ch.chapterId() + " tier10 attached exactly 9 TPA");
            check(FullSeasonJson.optIntMap(rd, "tier35AttachedEntitlements", "rd")
                            .equals(Map.of("TPA_COOLDOWN_COUPON", 18)),
                    "new full-season C" + ch.chapterId() + " tier35 attached exactly 18 TPA");
            for (String tierKey : List.of("tier10Choices", "tier35Choices")) {
                List<Object> choices = FullSeasonJson.reqArray(rd, tierKey, "rd");
                check(choices.size() >= 2, "new full-season C" + ch.chapterId() + " " + tierKey + " >=2 options");
                for (Object co : choices) {
                    Map<String, Object> coMap = FullSeasonJson.asObject(co, "choice");
                    Map<String, Integer> rw = FullSeasonJson.optIntMap(coMap, "rewards", "choice");
                    check(!rw.containsKey("TPA_COOLDOWN_COUPON"),
                            "new full-season C" + ch.chapterId() + " has no TPA choice option: " + coMap.get("choiceId"));
                }
            }
            // legacy signatures must not be reused for the changed new content
            String oldSig = oldFsResult.chapterSignatures().get("C" + ch.chapterId());
            String newSig = newFsResult.chapterSignatures().get("C" + ch.chapterId());
            check(!oldSig.equals(newSig), "new full-season C" + ch.chapterId() + " signature differs from old frozen");
            // old non-TPA options retained in new data
            Map<String, Map<String, Integer>> oldOpts = choiceRewards(oldFs.chapters().get(ch.chapterId() - 1).rewardDefinition());
            Map<String, Map<String, Integer>> newOpts = choiceRewards(rd);
            for (var e : oldOpts.entrySet()) {
                if (e.getValue().containsKey("TPA_COOLDOWN_COUPON")) continue;
                check(newOpts.containsKey(e.getKey()) && newOpts.get(e.getKey()).equals(e.getValue()),
                        "old full-season C" + ch.chapterId() + " option preserved: " + e.getKey());
            }
        }
    }

    private static Map<String, Map<String, Integer>> choiceRewards(Map<String, Object> rd) {
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>();
        for (String tierKey : List.of("tier10Choices", "tier35Choices")) {
            for (Object co : FullSeasonJson.reqArray(rd, tierKey, "rd")) {
                Map<String, Object> coMap = FullSeasonJson.asObject(co, "choice");
                String id = FullSeasonJson.reqString(coMap, "choiceId", "choice");
                out.put(id, FullSeasonJson.optIntMap(coMap, "rewards", "choice"));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 2. parser fail-closed

    private static void testFrozenAttachedParserFailClosed(Path oldFullJson, Path newFullJson, Path oldEra1Json) throws Exception {
        String rootStyle = "{\"rewardDefinition\":{"
                + "\"tier10AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":9},"
                + "\"tier35AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":18}}}";
        FrozenAttachedEntitlements spec = TypedChapterRewardModels.parseAttachedEntitlements(rootStyle);
        check(spec.tier10().equals(Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 9L)), "parse root tier10 = 9");
        check(spec.tier35().equals(Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 18L)), "parse root tier35 = 18");
        check(spec.forTier(TierQualification.TIER_10).get(EntitlementKind.TPA_COOLDOWN_COUPON) == 9L, "forTier TIER_10 = 9");
        check(spec.forTier(TierQualification.TIER_35).get(EntitlementKind.TPA_COOLDOWN_COUPON) == 18L, "forTier TIER_35 = 18");
        check(spec.forTier(TierQualification.NONE).isEmpty(), "forTier NONE is empty (no bonus)");

        String nestedStyle = "{\"chapter\":{\"rewardDefinition\":{"
                + "\"tier10AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":9},"
                + "\"tier35AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":18}}}}";
        check(!TypedChapterRewardModels.parseAttachedEntitlements(nestedStyle).isEmpty(),
                "parse nested era1 frozen chapter style works");

        String oldStyle = "{\"rewardDefinition\":{\"tier10Choices\":[{\"choiceId\":\"c1_t10_tpa\","
                + "\"tierMinScore\":10,\"rewards\":{\"TPA_COOLDOWN_COUPON\":1}}],"
                + "\"tier35Choices\":[{\"choiceId\":\"c1_t35_tpa\",\"tierMinScore\":35,"
                + "\"rewards\":{\"TPA_COOLDOWN_COUPON\":2}}],"
                + "\"guaranteedMementoId\":\"MEMENTO_CAMP_BANNER\",\"guaranteedMementoLabel\":\"x\","
                + "\"oneTierChoiceOnly\":true}}";
        check(TypedChapterRewardModels.parseAttachedEntitlements(oldStyle).isEmpty(),
                "old frozen payload without attached fields defaults to EMPTY (no bonus)");

        for (String bad : List.of(
                "{\"rewardDefinition\":{\"tier10AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":8}}}",
                "{\"rewardDefinition\":{\"tier35AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":19}}}",
                "{\"rewardDefinition\":{\"tier10AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":0}}}",
                "{\"rewardDefinition\":{\"tier10AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":-9}}}",
                "{\"rewardDefinition\":{\"tier10AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":9,\"CAMP_RESET_COUPON\":1}}}",
                "{\"rewardDefinition\":{\"tier10AttachedEntitlements\":{\"EXTRA_LAND_CHUNK\":9}}}",
                "{\"rewardDefinition\":{\"tier10AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":\"9\"}}}",
                "{\"rewardDefinition\":{\"tier35AttachedEntitlements\":{}}}",
                "{\"rewardDefinition\":{\"tier10AttachedEntitlements\":[]}}")) {
            boolean threw = false;
            try {
                TypedChapterRewardModels.parseAttachedEntitlements(bad);
            } catch (RuntimeException ex) {
                threw = true;
            }
            check(threw, "malformed attached entitlement rejected fail-closed: " + bad);
        }

        // FullSeasonLoader strict validation rejects malformed attached maps with JsonException.
        Map<String, Object> root = FullSeasonJson.readObjectFile(newFullJson);
        checkValidFullRoot(root);
        for (Object badVal : List.of(new FullSeasonJson.Num("8"), new FullSeasonJson.Num("-9"), new FullSeasonJson.Num("0"))) {
            Map<String, Object> copy = deepCopy(root);
            Map<String, Object> rd = fullRewardDef(copy, 1);
            Map<String, Object> asg = new TreeMap<>();
            asg.put("TPA_COOLDOWN_COUPON", badVal);
            rd.put("tier10AttachedEntitlements", asg);
            expectJsonException(() -> FullSeasonLoader.fromRoot(copy), "FullSeasonLoader rejects tier10 attached " + badVal);
        }
        Map<String, Object> copyExtra = deepCopy(root);
        Map<String, Object> rdExtra = fullRewardDef(copyExtra, 1);
        Map<String, Object> extra = new TreeMap<>();
        extra.put("TPA_COOLDOWN_COUPON", new FullSeasonJson.Num("9"));
        extra.put("CAMP_RESET_COUPON", new FullSeasonJson.Num("1"));
        rdExtra.put("tier10AttachedEntitlements", extra);
        expectJsonException(() -> FullSeasonLoader.fromRoot(copyExtra), "FullSeasonLoader rejects multi-grant attached map");

        // Era1JsonLoader strict parse rejects malformed attached entitlement quantity.
        String oldText = Files.readString(oldEra1Json, StandardCharsets.UTF_8);
        String needle = "\"landRewardsPending12\": true";
        int idx = oldText.indexOf(needle);
        check(idx > 0, "old era1 baseline contains landRewardsPending12");
        String mutated = oldText.substring(0, idx + needle.length())
                + ", \"tier10AttachedEntitlements\": {\"TPA_COOLDOWN_COUPON\": 8}"
                + oldText.substring(idx + needle.length());
        boolean era1Threw = false;
        try {
            Era1JsonLoader.parseJsonString(mutated, "mutated-era1");
        } catch (Era1JsonLoader.Era1JsonException ex) {
            era1Threw = true;
        }
        check(era1Threw, "Era1JsonLoader rejects attached TPA qty 8");

        // Old full-season baseline still loads & compiles cleanly (no attached requirement retroactively).
        FullSeasonModels.FullSeasonManifest oldFs = FullSeasonLoader.load(oldFullJson);
        check(FullSeasonLoader.load(newFullJson).chapters().size() == 16 && oldFs.chapters().size() == 16,
                "both full-season manifests strict-load");

        // Synthetic attached-era1 C1 fixture (tests/Season37SyntheticC1AttachedFixture.json) is strict-loadable.
        Path fixture = oldEra1Json.toAbsolutePath().getParent().getParent()
                .resolve("tests").resolve("Season37SyntheticC1AttachedFixture.json");
        if (Files.exists(fixture)) {
            Era1Models.Era1Manifest fx = Era1JsonLoader.load(fixture);
            var rd = fx.chapters().get(0).rewardDefinition();
            check(fx.chapters().size() == 1
                            && rd.tier10AttachedEntitlements().equals(Map.of("TPA_COOLDOWN_COUPON", 9))
                            && rd.tier35AttachedEntitlements().equals(Map.of("TPA_COOLDOWN_COUPON", 18)),
                    "synthetic C1 attached fixture strict-loads with exact 9/18");
            check(rd.tier10Choices().stream().noneMatch(o -> o.rewards().containsKey("TPA_COOLDOWN_COUPON"))
                            && rd.tier35Choices().stream().noneMatch(o -> o.rewards().containsKey("TPA_COOLDOWN_COUPON")),
                    "synthetic C1 attached fixture has no TPA choice option");
        }
    }

    private static void checkValidFullRoot(Map<String, Object> root) {
        FullSeasonLoader.fromRoot(root);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<String, Object> root) {
        return (Map<String, Object>) FullSeasonJson.deepCopy(root);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fullRewardDef(Map<String, Object> root, int chapterId) {
        List<Object> chapters = (List<Object>) root.get("chapters");
        Map<String, Object> ch = (Map<String, Object>) chapters.get(chapterId - 1);
        return (Map<String, Object>) ch.get("rewardDefinition");
    }

    @FunctionalInterface private interface ThrowingRunnable { void run() throws Exception; }

    private static void expectJsonException(ThrowingRunnable r, String msg) {
        boolean threw = false;
        try {
            r.run();
        } catch (FullSeasonJson.JsonException ex) {
            threw = true;
        } catch (Exception ex) {
            throw new AssertionError("expected JsonException: " + msg + " got " + ex, ex);
        }
        check(threw, msg);
    }

    // ------------------------------------------------------------------ 3. settlement boundaries + shared split + coexistence

    private static String attachedPayload(String prefix) {
        return "{\"rewardDefinition\":{"
                + "\"tier10Choices\":[{\"choiceId\":\"" + prefix + "_t10_supply\",\"tierMinScore\":10,"
                + "\"rewards\":{\"IRON_INGOT\":6}}],"
                + "\"tier35Choices\":[{\"choiceId\":\"" + prefix + "_t35_kit\",\"tierMinScore\":35,"
                + "\"rewards\":{\"IRON_INGOT\":16,\"SHIELD\":1}}],"
                + "\"guaranteedMementoId\":\"MEMENTO_CAMP_BANNER\",\"guaranteedMementoLabel\":\"测试纪念\","
                + "\"oneTierChoiceOnly\":true,"
                + "\"tier10AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":9},"
                + "\"tier35AttachedEntitlements\":{\"TPA_COOLDOWN_COUPON\":18}}}";
    }

    private static FrozenChapterRules attachedRules(String seasonId, int chapterId, String goalId, String kind, int target, int weightPct) {
        int era = (chapterId - 1) / 4;
        return FrozenChapterRules.freezeWithContent(
                seasonId, 1, chapterId, era, chapterId == 1 ? List.of() : List.of(chapterId - 1),
                List.of(new GoalSpec(goalId, 1, true, kind, target, weightPct)),
                Map.of("IRON_INGOT", 10),
                "tpa-attached-v1", "p3-c1-test", attachedPayload("t" + chapterId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void testSettlementBoundariesSharedSplitAndCoexist(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path ledger = dir.resolve("season-boundary-v1.ledger");
        Path acctFile = dir.resolve("account-boundary-v1.ledger");
        String seasonId = "s37-boundary";

        // Chapter 1: exact rational boundaries via real ledger settlement (goal target=100000 weight=100).
        FrozenChapterRules rules = FrozenChapterRules.freezeWithContent(
                seasonId, 1, 1, 0, List.of(),
                List.of(new GoalSpec("g_bound", 1, true, "visit", 100000, 100)),
                Map.of("IRON_INGOT", 10),
                "tpa-attached-v1", "p3-c1-test", attachedPayload("b1").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (SeasonLedger sl = SeasonLedger.createNew(ledger, seasonId, rules);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(acctFile)) {
            // 9.999 / 10 / 34.999 / 35 / 10.002 exact rational scores; sums exactly to target 100000.
            sl.creditObservation(1, "g_bound", P1, "ev-1", 9999);   // 9.999
            sl.creditObservation(1, "g_bound", P2, "ev-2", 10000);  // 10.000
            sl.creditObservation(1, "g_bound", P3, "ev-3", 34999);  // 34.999
            sl.creditObservation(1, "g_bound", P4, "ev-4", 35000);  // 35.000
            sl.creditObservation(1, "g_bound", P5, "ev-5", 10002);  // 10.002
            check(sl.isChapterCompleted(1), "boundary chapter completed");

            Map<UUID, RationalScore> scores = sl.settledScoresForChapter(1);
            check(scores.get(P1).equals(new RationalScore(BigInteger.valueOf(9999), BigInteger.valueOf(1000))),
                    "exact settled score 9.999");
            check(scores.get(P2).equals(new RationalScore(BigInteger.valueOf(10), BigInteger.ONE)),
                    "exact settled score 10");
            check(scores.get(P3).equals(new RationalScore(BigInteger.valueOf(34999), BigInteger.valueOf(1000))),
                    "exact settled score 34.999");
            check(scores.get(P4).equals(new RationalScore(BigInteger.valueOf(35), BigInteger.ONE)),
                    "exact settled score 35");
            check(scores.get(P5).equals(new RationalScore(BigInteger.valueOf(10002), BigInteger.valueOf(1000))),
                    "exact settled score 10.002");
            check(TypedChapterRewardModels.qualifyTier(BigInteger.valueOf(9999), BigInteger.valueOf(1000)) == TierQualification.NONE,
                    "9.999 -> NONE");
            check(TypedChapterRewardModels.qualifyTier(BigInteger.valueOf(10), BigInteger.ONE) == TierQualification.TIER_10,
                    "10 -> TIER_10");
            check(TypedChapterRewardModels.qualifyTier(BigInteger.valueOf(34999), BigInteger.valueOf(1000)) == TierQualification.TIER_10,
                    "34.999 -> TIER_10");
            check(TypedChapterRewardModels.qualifyTier(BigInteger.valueOf(35), BigInteger.ONE) == TierQualification.TIER_35,
                    "35 -> TIER_35");

            // Independent bonus receipts: 9.999 -> none; 10 / 34.999 / 10.002 -> 9; 35 -> 18 only (no stacking).
            check(sl.bonusReceipt(1, P1).isEmpty(), "<10 (9.999) creates NO bonus receipt");
            PersistedBonusReceipt b2 = sl.bonusReceipt(1, P2).orElseThrow();
            check(b2.tier() == TierQualification.TIER_10
                            && b2.coupons().equals(Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 9L))
                            && b2.status() == ReceiptStatus.AVAILABLE,
                    "10 -> TIER_10 bonus 9 AVAILABLE");
            check(b2.receiptId().equals(seasonId + ":c1:" + P2 + ":bonus"), "bonus sourceId season/c1/player/bonus");
            PersistedBonusReceipt b3 = sl.bonusReceipt(1, P3).orElseThrow();
            check(b3.tier() == TierQualification.TIER_10
                            && b3.coupons().equals(Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 9L)),
                    "34.999 -> TIER_10 bonus 9");
            PersistedBonusReceipt b4 = sl.bonusReceipt(1, P4).orElseThrow();
            check(b4.tier() == TierQualification.TIER_35
                            && b4.coupons().equals(Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 18L))
                            && b4.coupons().size() == 1,
                    "35 -> single TIER_35 bonus 18 (no stacking, no extra 9)");
            check(sl.bonusReceipt(1, P5).orElseThrow().coupons().equals(Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 9L)),
                    "10.002 -> bonus 9");
            check(sl.allBonusReceipts().size() == 4, "exactly 4 bonus receipts (TIER_35 single receipt)");
            // Separate from shared pool / choice / memento receipts
            check(sl.choiceReceipt(1, P4).isPresent() && sl.mementoReceipt(1, P4).isPresent(),
                    "choice & memento receipts still created separately");
            check(sl.receiptStatus(1, P4) == ReceiptStatus.AVAILABLE, "shared pool receipt still separate AVAILABLE");

            // Zero-score / unauthorized player refused
            AttachedBonusRewardCoordinator coord = new AttachedBonusRewardCoordinator(sl, acct);
            check(coord.claimBonus(1, P1).code() == BonusClaimCode.NOT_FOUND, "zero-bonus (9.999) claim refused NOT_FOUND");
            check(coord.claimBonus(1, P7).code() == BonusClaimCode.NOT_FOUND, "unrelated/unauthorized UUID claim NOT_FOUND");
            check(acct.balance(P7, EntitlementKind.TPA_COOLDOWN_COUPON) == 0L, "unauthorized player balance untouched");

            // Coexist: tier-35 player claims a non-TPA tier choice AND the attached bonus independently.
            TypedRewardCoordinator choiceCoord = new TypedRewardCoordinator(sl, acct, new DeliveryGateway() {
                @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
                @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return true; }
                @Override public void savePlayerData(UUID player) {}
            });
            var choiceOut = choiceCoord.claimChapterChoice(1, P4, "b1_t35_kit");
            check(choiceOut.code() == ChoiceClaimCode.COMPLETED, "P4 claims non-TPA tier35 choice");
            check(sl.choiceReceipt(1, P4).orElseThrow().lockedChoiceId().equals("b1_t35_kit"),
                    "choice locked to non-TPA option");
            var bonusOut = coord.claimBonus(1, P4);
            check(bonusOut.code() == BonusClaimCode.COMPLETED && bonusOut.grantedCoupons() == 18L
                            && bonusOut.accountBalanceAfter() == 18L,
                    "P4 claims attached bonus 18 simultaneously with non-TPA choice");
            check(acct.balance(P4, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L, "P4 TPA balance = 18 (not stacked to 27)");
            check(sl.bonusReceipt(1, P4).orElseThrow().status() == ReceiptStatus.DONE, "P4 bonus receipt DONE");
            check(sl.choiceReceipt(1, P4).orElseThrow().status() == ReceiptStatus.DONE, "P4 choice DONE separately");
            check(coord.claimBonus(1, P4).code() == BonusClaimCode.ALREADY_DONE, "duplicate P4 bonus claim idempotent ALREADY_DONE");
            check(acct.balance(P4, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L, "duplicate claim never double-grants");

            // Different accounts different contributions (10 -> 9, 35 -> 18)
            check(coord.claimBonus(1, P2).grantedCoupons() == 9L
                            && acct.balance(P2, EntitlementKind.TPA_COOLDOWN_COUPON) == 9L,
                    "P2 (score 10) receives 9");
            check(coord.claimBonus(1, P3).grantedCoupons() == 9L, "P3 (34.999) receives 9");
            check(acct.balance(P4, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L
                            && acct.balance(P2, EntitlementKind.TPA_COOLDOWN_COUPON) == 9L,
                    "two accounts have different balances based on exact contribution");
        }

        // Cold reopen must pass strict bonus receipt validation and preserve states.
        try (SeasonLedger sl = SeasonLedger.openExisting(ledger, seasonId);
             AccountEntitlementLedger acct = AccountEntitlementLedger.openExisting(acctFile)) {
            check(sl.bonusReceipt(1, P4).orElseThrow().status() == ReceiptStatus.DONE, "P4 bonus DONE survives restart");
            check(sl.bonusReceipt(1, P5).orElseThrow().status() == ReceiptStatus.AVAILABLE, "P5 bonus still AVAILABLE after restart");
            AttachedBonusRewardCoordinator coord = new AttachedBonusRewardCoordinator(sl, acct);
            check(coord.claimBonus(1, P5).code() == BonusClaimCode.COMPLETED
                            && acct.balance(P5, EntitlementKind.TPA_COOLDOWN_COUPON) == 9L,
                    "P5 claims 9 after cold restart");
            check(coord.claimBonus(1, P4).code() == BonusClaimCode.ALREADY_DONE
                            && acct.balance(P4, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L,
                    "P4 still 18 after restart, no re-grant");
        }

        // Real native C4-only shared-defense contribution split; arbitrary chapter/token rejected.
        Path sharedLedger = dir.resolve("season-shared-v1.ledger");
        Path sharedAcct = dir.resolve("account-shared-v1.ledger");
        String sharedSeason = "s37-shared";
        UUID qa1 = UUID.fromString("402ccf6f-19ad-35cc-8e79-12d40a4079f5");
        UUID qa2 = UUID.fromString("3cb463bb-0890-3376-b310-a576d81394f5");
        FrozenChapterRules first = attachedRules(sharedSeason, 1, "g_pre1", "visit", 1, 100);
        FrozenChapterRules sharedRules = FrozenChapterRules.freezeWithContent(
                sharedSeason, 1, 4, 0, List.of(3),
                List.of(new GoalSpec("c4_defense_hold", 1, true, "visit", 1, 100)),
                Map.of("IRON_INGOT", 10), "tpa-attached-v1", "p3-c1-test",
                attachedPayload("sh1").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (SeasonLedger sl = SeasonLedger.createNew(sharedLedger, sharedSeason, first);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(sharedAcct)) {
            Map<UUID, UUID> kills = new LinkedHashMap<>();
            for (int i=0;i<4;i++) kills.put(UUID.randomUUID(), qa1);
            for (int i=0;i<2;i++) kills.put(UUID.randomUUID(), qa2);
            SeasonDefenseReceipt wrong = new SeasonDefenseReceipt(UUID.randomUUID(), "g_pre1", "site_shared",
                    "wasteland", "lease_shared_wrong", 1000L, 2000L, Set.of(qa1,qa2), kills, 2, 3, false);
            check(sl.creditSharedDefenseContribution(1, wrong) == 0, "arbitrary chapter observation remains rejected");
            for(int ch=1;ch<=3;ch++) {
                if(ch>1) sl.openChapter(attachedRules(sharedSeason,ch,"g_pre"+ch,"visit",1,100));
                sl.creditObservation(ch,"g_pre"+ch,qa1,"shared-pre-"+ch,1);
                check(sl.isChapterCompleted(ch), "previous chapter completed "+ch);
            }
            sl.openChapter(sharedRules);
            SeasonDefenseReceipt receipt = new SeasonDefenseReceipt(
                    UUID.randomUUID(), "c4_defense_hold", "site_shared", "wasteland", "lease_shared",
                    1000L, 2000L, new LinkedHashSet<>(List.of(qa1, qa2)), kills, 2, 3, false);
            int accepted = sl.creditSharedDefenseContribution(4, receipt);
            check(accepted == 1 && sl.isChapterCompleted(4), "real shared defense contribution completes C4 goal");
            Map<UUID, RationalScore> scores = sl.settledScoresForChapter(4);
            check(scores.get(qa1).equals(new RationalScore(BigInteger.valueOf(200), BigInteger.valueOf(3))),
                    "shared split QA1 exact 200/3 = 66.666...");
            check(scores.get(qa2).equals(new RationalScore(BigInteger.valueOf(100), BigInteger.valueOf(3))),
                    "shared split QA2 exact 100/3 = 33.333...");
            PersistedBonusReceipt sb1 = sl.bonusReceipt(4, qa1).orElseThrow();
            PersistedBonusReceipt sb2 = sl.bonusReceipt(4, qa2).orElseThrow();
            check(sb1.tier() == TierQualification.TIER_35 && sb1.coupons().equals(Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 18L)),
                    "shared split QA1 200/3 -> TIER_35 -> 18");
            check(sb2.tier() == TierQualification.TIER_10 && sb2.coupons().equals(Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 9L)),
                    "shared split QA2 100/3 -> TIER_10 -> 9");
            AttachedBonusRewardCoordinator coord = new AttachedBonusRewardCoordinator(sl, acct);
            check(coord.claimBonus(4, qa1).code() == BonusClaimCode.COMPLETED
                            && coord.claimBonus(4, qa2).code() == BonusClaimCode.COMPLETED
                            && acct.balance(qa1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L
                            && acct.balance(qa2, EntitlementKind.TPA_COOLDOWN_COUPON) == 9L,
                    "shared split bonus claims succeed with exact 18 / 9 balances");
        }
    }

    // ------------------------------------------------------------------ 4. claim lifecycle faults/restart/service

    private static void testClaimLifecycleFaultsRestartAndService(Path dir) throws Exception {
        Files.createDirectories(dir);

        // 4a. AccountEntitlementService read/consume bridge confirms balance; no public grant exposed.
        for (Method m : AccountEntitlementService.class.getMethods()) {
            check(!m.getName().toLowerCase().contains("grant"),
                    "AccountEntitlementService has no public grant method: " + m.getName());
        }
        check(AttachedBonusRewardCoordinator.class.getDeclaredMethods().length > 0, "coordinator present");
        for (Method m : AttachedBonusRewardCoordinator.class.getDeclaredMethods()) {
            for (Class<?> pt : m.getParameterTypes()) {
                check(!pt.getName().contains("DeliveryGateway") && !pt.getName().contains("Inventory"),
                        "bonus coordinator has no DeliveryGateway/Inventory dependency: " + m.getName());
            }
        }
        Path svcDir = dir.resolve("svc");
        Files.createDirectories(svcDir);
        FrozenChapterRules svcRules = attachedRules("s37-service", 1, "g_svc", "visit", 1000, 100);
        try (SeasonLedger sl = SeasonLedger.createNew(svcDir.resolve("sl-v1.ledger"), "s37-service", svcRules);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(svcDir.resolve("acct-v1.ledger"))) {
            sl.creditObservation(1, "g_svc", P1, "svc-1", 350); // 35 -> TIER_35 -> 18
            sl.creditObservation(1, "g_svc", P2, "svc-2", 650); // 65 -> TIER_35 -> 18 (completes)
            AttachedBonusRewardCoordinator coord = new AttachedBonusRewardCoordinator(sl, acct);
            check(coord.claimBonus(1, P1).code() == BonusClaimCode.COMPLETED, "service test P1 bonus claim");
            AccountEntitlementService api = AccountEntitlementService.backedBy(acct,
                    u -> u.equals(P1) || u.equals(P2), () -> true);
            check(api.isLedgerAvailable(), "AccountEntitlementService available");
            check(api.availableBalance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L,
                    "AccountEntitlementService read confirms 18 bonus coupons");
            var view1 = api.viewOwnAccount(P1).orElseThrow();
            check(view1.totalBalances().get(EntitlementKind.TPA_COOLDOWN_COUPON) == 18L
                            && view1.totalBalances().size() == 1,
                    "own-account view shows exactly 18 TPA coupons only");
            var res = api.reserveConsumableCoupon("svc-tx-1", P1, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, "tpa_cd_bypass");
            check(res.outcome() == ReserveOutcome.RESERVED && api.availableBalance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 17L,
                    "consume reserve lowers available to 17");
            check(api.commitConsumableCoupon("svc-tx-1", P1, true)
                            && api.availableBalance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 17L
                            && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 17L,
                    "consume commit decrements total to 17");
            var rel = api.reserveConsumableCoupon("svc-tx-2", P1, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, "tpa_cd_bypass");
            check(rel.outcome() == ReserveOutcome.RESERVED, "reserve for release");
            check(api.releaseConsumableCoupon("svc-tx-2", P1, "player_moved")
                            && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 17L,
                    "release consumes zero");
            // P2 still untouched until claimed; P1 cannot claim P2's bonus.
            check(coord.claimBonus(1, P2).code() == BonusClaimCode.COMPLETED
                            && acct.balance(P2, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L,
                    "P2 claims own 18 independently");
        }

        // 4b. SeasonLedger DONE-commit crash -> cold restart reconcilie without double grant.
        Path crashDir = dir.resolve("done-crash");
        Files.createDirectories(crashDir);
        Path crashLedger = crashDir.resolve("sl-v1.ledger");
        Path crashAcct = crashDir.resolve("acct-v1.ledger");
        FrozenChapterRules crashRules = attachedRules("s37-crash", 1, "g_crash", "visit", 1000, 100);
        try (SeasonLedger sl = SeasonLedger.createNew(crashLedger, "s37-crash", crashRules);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(crashAcct)) {
            sl.creditObservation(1, "g_crash", P1, "cr-1", 1000); // solo 100 -> 18
            int[] moves = {0};
            sl.setFaultHook((pt, p) -> {
                if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    moves[0]++;
                    if (moves[0] == 2) throw new java.io.IOException("SIM_DONE_COMMIT_CRASH");
                }
            });
            AttachedBonusRewardCoordinator coord = new AttachedBonusRewardCoordinator(sl, acct);
            var out = coord.claimBonus(1, P1);
            check(out.code() == BonusClaimCode.RECONCILED_WITHOUT_GRANT,
                    "SeasonLedger DONE commit fault leaves grant applied / receipt IN_FLIGHT: " + out);
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L, "account grant already durable (18)");
            check(sl.bonusReceipt(1, P1).orElseThrow().status() == ReceiptStatus.IN_FLIGHT,
                    "bonus receipt remains IN_FLIGHT after DONE commit fault");
            check(sl.fault().isPresent(), "season ledger sticky fault active");
        }
        try (SeasonLedger sl = SeasonLedger.openExisting(crashLedger, "s37-crash");
             AccountEntitlementLedger acct = AccountEntitlementLedger.openExisting(crashAcct)) {
            check(sl.bonusReceipt(1, P1).orElseThrow().status() == ReceiptStatus.IN_FLIGHT,
                    "cold reload shows bonus IN_FLIGHT");
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L, "cold reload balance is 18");
            AttachedBonusRewardCoordinator coord = new AttachedBonusRewardCoordinator(sl, acct);
            var rec = coord.claimBonus(1, P1);
            check(rec.code() == BonusClaimCode.COMPLETED && rec.grantedCoupons() == 18L,
                    "retry after cold restart reconciles to DONE via idempotent grant readback: " + rec);
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L, "ZERO double grant on recovery (still 18)");
            check(sl.bonusReceipt(1, P1).orElseThrow().status() == ReceiptStatus.DONE, "receipt now DONE");
        }
        try (SeasonLedger sl = SeasonLedger.openExisting(crashLedger, "s37-crash");
             AccountEntitlementLedger acct = AccountEntitlementLedger.openExisting(crashAcct)) {
            var again = new AttachedBonusRewardCoordinator(sl, acct).claimBonus(1, P1);
            check(again.code() == BonusClaimCode.ALREADY_DONE
                            && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L,
                    "second cold restart duplicate claim still ALREADY_DONE / 18");
        }

        // 4c. Account grant persist fault -> IN_FLIGHT, cold restart retry succeeds once.
        Path acctFaultDir = dir.resolve("acct-fault");
        Files.createDirectories(acctFaultDir);
        Path afLedger = acctFaultDir.resolve("sl-v1.ledger");
        Path afAcct = acctFaultDir.resolve("acct-v1.ledger");
        FrozenChapterRules afRules = attachedRules("s37-acctfault", 1, "g_af", "visit", 1000, 100);
        try (SeasonLedger sl = SeasonLedger.createNew(afLedger, "s37-acctfault", afRules);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(afAcct)) {
            sl.creditObservation(1, "g_af", P1, "af-1", 1000);
            acct.setFaultHook((pt, p) -> {
                if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    throw new java.io.IOException("SIM_ACCOUNT_GRANT_WRITE_FAULT");
                }
            });
            var out = new AttachedBonusRewardCoordinator(sl, acct).claimBonus(1, P1);
            check(out.code() == BonusClaimCode.GRANT_FAILED_IN_FLIGHT,
                    "account grant write fault leaves receipt IN_FLIGHT: " + out);
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 0L, "faulted account grant not applied");
            check(acct.fault().isPresent(), "account ledger sticky fault");
            check(sl.bonusReceipt(1, P1).orElseThrow().status() == ReceiptStatus.IN_FLIGHT,
                    "season bonus receipt persists IN_FLIGHT across account fault");
        }
        try (SeasonLedger sl = SeasonLedger.openExisting(afLedger, "s37-acctfault");
             AccountEntitlementLedger acct = AccountEntitlementLedger.openExisting(afAcct)) {
            check(sl.bonusReceipt(1, P1).orElseThrow().status() == ReceiptStatus.IN_FLIGHT && acct.fault().isEmpty(),
                    "reopen shows IN_FLIGHT, fresh account store has no fault");
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 0L, "no grant persisted after write fault");
            AttachedBonusRewardCoordinator coord = new AttachedBonusRewardCoordinator(sl, acct);
            var rec = coord.claimBonus(1, P1);
            check(rec.code() == BonusClaimCode.COMPLETED && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L,
                    "retry after reopen grants exactly 18 and completes: " + rec);
            check(sl.bonusReceipt(1, P1).orElseThrow().status() == ReceiptStatus.DONE, "bonus DONE after recovery");
            check(coord.claimBonus(1, P1).code() == BonusClaimCode.ALREADY_DONE
                            && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L,
                    "no double grant after successful recovery");
        }

        // 4d. Season begin-claim persist fault -> receipt remains AVAILABLE, retry succeeds once.
        Path beginDir = dir.resolve("begin-fault");
        Files.createDirectories(beginDir);
        Path bfLedger = beginDir.resolve("sl-v1.ledger");
        Path bfAcct = beginDir.resolve("acct-v1.ledger");
        FrozenChapterRules bfRules = attachedRules("s37-beginfault", 1, "g_bf", "visit", 1000, 100);
        try (SeasonLedger sl = SeasonLedger.createNew(bfLedger, "s37-beginfault", bfRules);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(bfAcct)) {
            sl.creditObservation(1, "g_bf", P1, "bf-1", 1000);
            sl.setFaultHook((pt, p) -> {
                if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    throw new java.io.IOException("SIM_BEGIN_CLAIM_WRITE_FAULT");
                }
            });
            var out = new AttachedBonusRewardCoordinator(sl, acct).claimBonus(1, P1);
            check(out.code() == BonusClaimCode.GRANT_FAILED_IN_FLIGHT
                            && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 0L,
                    "beginBonusClaim persist fault grants nothing: " + out);
            check(sl.bonusReceipt(1, P1).orElseThrow().status() == ReceiptStatus.AVAILABLE,
                    "receipt stays AVAILABLE after failed begin persist");
        }
        try (SeasonLedger sl = SeasonLedger.openExisting(bfLedger, "s37-beginfault");
             AccountEntitlementLedger acct = AccountEntitlementLedger.openExisting(bfAcct)) {
            AttachedBonusRewardCoordinator coord = new AttachedBonusRewardCoordinator(sl, acct);
            check(coord.claimBonus(1, P1).code() == BonusClaimCode.COMPLETED
                            && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L,
                    "retry after reopen completes begin fault case");
            check(coord.claimBonus(1, P1).code() == BonusClaimCode.ALREADY_DONE
                            && acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 18L,
                    "no double grant in begin fault case");
        }

        // 4e. Legacy frozen content (old resources/era1-content.json) has NO bonus receipts, old choice flow intact.
        Path legacyDir = dir.resolve("legacy");
        Files.createDirectories(legacyDir);
        Era1Models.Era1Manifest oldManifest = Era1JsonLoader.load(Path.of(legacyEra1Path));
        FrozenChapterRules oldC1 = Era1Compiler.compile(oldManifest).chapters().get(1).frozenRules();
        Path legacyLedger = legacyDir.resolve("season-legacy-v1.ledger");
        Path legacyAcct = legacyDir.resolve("account-legacy-v1.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(legacyLedger, oldC1.seasonId(), oldC1);
             AccountEntitlementLedger acct = AccountEntitlementLedger.createNew(legacyAcct)) {
            int seq = 0;
            for (GoalSpec g : oldC1.goals()) {
                if (!g.mandatory()) continue;
                if (g.requiresSideEffectTx()) {
                    var tx = sl.reserveDonationTx("ltx-" + (++seq), 1, g.goalId(), P1, g.target()).orElseThrow();
                    check(sl.resolveDonationTx(tx.txId(), true), "legacy settle goal " + g.goalId());
                } else {
                    check(sl.creditObservation(1, g.goalId(), P1, "lev-" + (++seq), g.target()) == g.target(),
                            "legacy settle goal " + g.goalId());
                }
            }
            check(sl.isChapterCompleted(1), "legacy C1 completed");
            check(sl.allBonusReceipts().isEmpty(), "old frozen content creates ZERO bonus receipts");
            check(sl.bonusReceipt(1, P1).isEmpty(), "old frozen C1 P1 has no bonus receipt");
            var oldChoice = sl.choiceReceipt(1, P1).orElseThrow();
            check(oldChoice.options().containsKey("c1_t35_tpa"), "old frozen choice still has legacy TPA option");
            // Old choice claim behavior unchanged: grants 2 TPA as before.
            TypedRewardCoordinator oldCoord = new TypedRewardCoordinator(sl, acct, new DeliveryGateway() {
                @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
                @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return true; }
                @Override public void savePlayerData(UUID player) {}
            });
            check(oldCoord.claimChapterChoice(1, P1, "c1_t35_tpa").code() == ChoiceClaimCode.COMPLETED,
                    "old choice claim still completes with legacy data");
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 2L,
                    "old choice grants legacy 2 TPA (history behavior unchanged, no new bonus)");
            check(sl.bonusReceipt(1, P1).isEmpty() && sl.allBonusReceipts().isEmpty(),
                    "claiming old TPA choice never derives/creates a bonus receipt");
            check(new AttachedBonusRewardCoordinator(sl, acct).claimBonus(1, P1).code() == BonusClaimCode.NOT_FOUND,
                    "bonus claim on old frozen content refused NOT_FOUND");
        }
        // Old ledger reopens cleanly and fabricates zero bonus receipts.
        try (SeasonLedger sl = SeasonLedger.openExisting(legacyLedger, oldC1.seasonId());
             AccountEntitlementLedger acct = AccountEntitlementLedger.openExisting(legacyAcct)) {
            check(sl.allBonusReceipts().isEmpty(), "old ledger reopen has zero fabricated bonus receipts");
            check(acct.balance(P1, EntitlementKind.TPA_COOLDOWN_COUPON) == 2L, "old account balance preserved");
        }
    }

    private static String legacyEra1Path;

    // ------------------------------------------------------------------ 5. tamper fail-closed

    private static void testTamperFailClosed(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path ledger = dir.resolve("tamper-v1.ledger");
        FrozenChapterRules rules = attachedRules("s37-tamper", 1, "g_tamper", "visit", 1000, 100);
        try (SeasonLedger sl = SeasonLedger.createNew(ledger, "s37-tamper", rules)) {
            sl.creditObservation(1, "g_tamper", P1, "t-1", 1000); // 100 -> TIER_35 -> 18
            check(sl.bonusReceipt(1, P1).orElseThrow().status() == ReceiptStatus.AVAILABLE, "tamper fixture bonus AVAILABLE");
        }
        String raw = Files.readString(ledger, StandardCharsets.US_ASCII);
        String body = raw.substring(0, raw.lastIndexOf('\n', raw.length() - 2) + 1);
        String tamperedBody = body
                .replace("K|bonus.c1." + P1 + ".tier|TIER_35", "K|bonus.c1." + P1 + ".tier|TIER_10")
                .replace("K|bonus.c1." + P1 + ".entitlements|TPA_COOLDOWN_COUPON:18",
                        "K|bonus.c1." + P1 + ".entitlements|TPA_COOLDOWN_COUPON:9");
        check(!tamperedBody.equals(body), "tamper fixture modified bonus lines");
        Path tampered = dir.resolve("tampered-v1.ledger");
        Files.write(tampered, DurableCanonicalStore.frameCanonicalBody(tamperedBody));
        boolean corrupt = false;
        try (SeasonLedger ignored = SeasonLedger.openExisting(tampered, "s37-tamper")) {
        } catch (DurableCanonicalStore.StoreException ex) {
            corrupt = ex.reason() == DurableCanonicalStore.Reason.CORRUPT;
        }
        check(corrupt, "tampered bonus receipt (valid checksum, wrong frozen/score tier) rejected CORRUPT");
    }
}
