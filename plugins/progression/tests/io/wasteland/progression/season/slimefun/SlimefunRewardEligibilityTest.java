package io.wasteland.progression.season.slimefun;

import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.FrozenCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ApprovalEntry;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.FrozenApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CloneCheck;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.DisplayState;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.ItemProbe;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.PlayerProbe;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.PreviewResult;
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
import java.util.function.Function;

/**
 * Pure rule tests for Slimefun reward eligibility. These tests use no Bukkit/Paper runtime and
 * do NOT execute the actual Slimefun adapter; Root must still run the Paper integration checks
 * listed in RESULT.md.
 */
public final class SlimefunRewardEligibilityTest {
    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void expectBlocked(CandidateVerdict v, SlimefunRewardFailure failure, String msg) {
        check(v != null && !v.selectable(), msg + " not selectable");
        check(v.primaryFailure() == failure, msg + " primary=" + v.primaryFailure() + " expected=" + failure);
        check(v.displayState() == DisplayState.BLOCKED, msg + " state=" + v.displayState());
        check(v.hasFailure(failure), msg + " failures contain " + failure);
    }

    private static void expectPending(CandidateVerdict v, SlimefunRewardFailure failure, String msg) {
        check(v != null && !v.selectable(), msg + " not selectable");
        check(v.primaryFailure() == failure, msg + " primary=" + v.primaryFailure() + " expected=" + failure);
        check(v.displayState() == DisplayState.PENDING_RECHECK, msg + " state=" + v.displayState());
    }

    private static void expectEligible(CandidateVerdict v, String msg) {
        check(v != null && v.selectable(), msg + " selectable");
        check(v.displayState() == DisplayState.ELIGIBLE, msg + " state=" + v.displayState());
        check(v.failures().isEmpty(), msg + " no failures");
        check(v.primaryFailure() == null, msg + " no primary failure");
    }

    private static String keyOf(String id) {
        return "slimefun:" + id.toLowerCase(Locale.ROOT);
    }

    private static long ridOf(String id) {
        return Integer.toUnsignedLong(id.hashCode());
    }

    private static TreeMap<String, ApprovalEntry> defaultEntries(FrozenCatalog catalog) {
        TreeMap<String, ApprovalEntry> entries = new TreeMap<>();
        for (String id : catalog.entries().keySet()) {
            entries.put(id, ApprovalEntry.hasResearch(id, true, true, keyOf(id), ridOf(id)));
        }
        return entries;
    }

    private static FrozenApproval approval(FrozenCatalog catalog, Map<String, ApprovalEntry> entries) {
        return new FrozenApproval("approval-test-1", SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION,
                catalog.digestSha256(), entries);
    }

    private static FrozenApproval defaultApproval(FrozenCatalog catalog) {
        return approval(catalog, defaultEntries(catalog));
    }

    private static SettlementContext ctx(int era) {
        return new SettlementContext(era, SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION);
    }

    private static PlayerProbe readyPlayer() {
        return new PlayerProbe(true, true, true, true, true);
    }

    private static ItemProbe item(String id, boolean unlocked) {
        return new ItemProbe(true, false, false, true, 64, true, keyOf(id), ridOf(id), unlocked, true);
    }

    private static ItemProbe noResearchItem() {
        return new ItemProbe(true, false, false, true, 64, false, null, null, false, true);
    }

    private static ItemProbe unknownUnlockItem(String id) {
        return new ItemProbe(true, false, false, true, 64, true, keyOf(id), ridOf(id), false, false);
    }

    private static RewardLine sf(String id, int qty) {
        return new RewardLine(LineKind.SLIMEFUN_ITEM, id, qty);
    }

    private static RewardLine vanilla(String id, int qty) {
        return new RewardLine(LineKind.VANILLA_MATERIAL, id, qty);
    }

    private static RewardLine otherTyped(String id, int qty) {
        return new RewardLine(LineKind.OTHER_TYPED, id, qty);
    }

    private static CandidateVerdict eval(SlimefunRewardEligibilityResolver r, String id, int qty, PlayerProbe p, ItemProbe item) {
        return r.evaluate(new CandidateRequest(id, qty), p, item);
    }

    public static void main(String[] args) throws Exception {
        Path draftPath = Path.of(args.length > 0 ? args[0] : "P3-38-REWARD-DRAFT.json");
        String draftJson = Files.readString(draftPath, StandardCharsets.UTF_8);
        FrozenCatalog catalog = testFrozenCatalogFromDraftOnly(draftJson);
        testEligibleBaselineAndEraGate(catalog);
        testUnknownAndInvalid(catalog);
        testResearchGates(catalog);
        testNoResearchDefaultDenyAndExplicitRootApproval(catalog);
        testDisabledWorldUnavailable(catalog);
        testMissingApprovalAndVersionBinding(catalog, draftJson);
        testCloneIdentityAndAmount();
        testMixedGroupAtomicity(catalog);
        testPreviewAndRecheckSemantics(catalog);
        System.out.println("SLIMEFUN_REWARD_ELIGIBILITY_TESTS_OK assertions=" + assertions);
    }

    // 1. Catalog uses only P3-38-REWARD-DRAFT.json slimefunCatalog and freezes IDs + minEra.
    private static FrozenCatalog testFrozenCatalogFromDraftOnly(String draftJson) {
        FrozenCatalog catalog = SlimefunFrozenRewardCatalog.freezeFromDraftJson(draftJson);
        check(catalog.entries().size() == 24, "draft catalog has 24 candidates, got " + catalog.entries().size());
        check(catalog.lookup("PORTABLE_CRAFTER").orElseThrow().minEra() == 0, "PORTABLE_CRAFTER minEra 0");
        check(catalog.lookup("BANDAGE").orElseThrow().minEra() == 0, "BANDAGE minEra 0");
        check(catalog.lookup("STEEL_INGOT").orElseThrow().minEra() == 1, "STEEL_INGOT minEra 1");
        check(catalog.lookup("ELECTRIC_INGOT_FACTORY").orElseThrow().minEra() == 2, "ELECTRIC_INGOT_FACTORY minEra 2");
        check(catalog.lookup("LARGE_CAPACITOR").orElseThrow().minEra() == 3, "LARGE_CAPACITOR minEra 3");
        check(catalog.lookup("REINFORCED_ALLOY_MULTI_TOOL").orElseThrow().minEra() == 3, "REINFORCED_ALLOY_MULTI_TOOL minEra 3");
        check(catalog.digestSha256().matches("[0-9a-f]{64}"), "catalog digest is sha-256 hex");
        check(catalog.lookup("COPPER_DUST").isEmpty(), "COPPER_DUST not in frozen draft catalog");
        check(catalog.lookup("GOLD_DUST").isEmpty(), "GOLD_DUST not in frozen draft catalog");
        check(catalog.lookup("GOLD_INGOT").isEmpty(), "GOLD_INGOT is vanilla not SF catalog");
        check(catalog.lookup("steel_ingot").isEmpty(), "catalog lookup is case-sensitive strict ID");
        check(!catalog.sourceVersion().isBlank(), "draft source version recorded");
        return catalog;
    }

    // 2. Low era blocked by frozen settlement era; equal minEra allowed. Richer candidate must not bypass.
    private static void testEligibleBaselineAndEraGate(FrozenCatalog catalog) {
        FrozenApproval ap = defaultApproval(catalog);
        PlayerProbe p = readyPlayer();
        SlimefunRewardEligibilityResolver r1 = new SlimefunRewardEligibilityResolver(catalog, ap, ctx(1));

        CandidateVerdict ok = eval(r1, "STEEL_INGOT", 4, p, item("STEEL_INGOT", true));
        expectEligible(ok, "STEEL_INGOT era1 researched");
        check(keyOf("STEEL_INGOT").equals(ok.effectiveResearchKey()), "effective research key recorded");
        check(ok.minEra() == 1, "verdict carries frozen minEra");

        expectBlocked(eval(r1, "ELECTRIC_INGOT_FACTORY", 1, p, item("ELECTRIC_INGOT_FACTORY", true)),
                SlimefunRewardFailure.ERA_TOO_LOW, "minEra2 blocked at frozen era1");

        SlimefunRewardEligibilityResolver r0 = new SlimefunRewardEligibilityResolver(catalog, ap, ctx(0));
        expectEligible(eval(r0, "PORTABLE_CRAFTER", 1, p, item("PORTABLE_CRAFTER", true)),
                "PORTABLE_CRAFTER allowed at era0");
        check(new SlimefunRewardEligibilityResolver(catalog, ap, ctx(0))
                .evaluate(new CandidateRequest("PORTABLE_CRAFTER", 1), p, item("PORTABLE_CRAFTER", true)).selectable(),
                "era0 baseline repeatable");
        expectBlocked(eval(r0, "STEEL_INGOT", 4, p, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.ERA_TOO_LOW, "STEEL_INGOT blocked at frozen era0");

        SlimefunRewardEligibilityResolver r2 = new SlimefunRewardEligibilityResolver(catalog, ap, ctx(2));
        expectEligible(eval(r2, "ELECTRIC_INGOT_FACTORY", 1, p, item("ELECTRIC_INGOT_FACTORY", true)),
                "minEra2 allowed at frozen era2");
        expectBlocked(eval(r2, "LARGE_CAPACITOR", 1, p, item("LARGE_CAPACITOR", true)),
                SlimefunRewardFailure.ERA_TOO_LOW, "LARGE_CAPACITOR blocked at frozen era2");

        SlimefunRewardEligibilityResolver r3 = new SlimefunRewardEligibilityResolver(catalog, ap, ctx(3));
        expectEligible(eval(r3, "LARGE_CAPACITOR", 1, p, item("LARGE_CAPACITOR", true)),
                "minEra3 allowed at frozen era3");
        expectEligible(eval(r3, "REINFORCED_ALLOY_INGOT", 4, p, item("REINFORCED_ALLOY_INGOT", true)),
                "minEra3 rare material at era3");
    }

    // 3. Unknown IDs and malformed IDs/quantities fail closed; draft-only policy rejects non-catalog SF IDs.
    private static void testUnknownAndInvalid(FrozenCatalog catalog) {
        FrozenApproval ap = defaultApproval(catalog);
        PlayerProbe p = readyPlayer();
        SlimefunRewardEligibilityResolver r = new SlimefunRewardEligibilityResolver(catalog, ap, ctx(3));

        expectBlocked(eval(r, "COPPER_DUST", 1, p, item("COPPER_DUST", true)),
                SlimefunRewardFailure.UNKNOWN_ID, "COPPER_DUST unknown despite being a real SF id");
        expectBlocked(eval(r, "GOLD_DUST", 1, p, item("GOLD_DUST", true)),
                SlimefunRewardFailure.UNKNOWN_ID, "GOLD_DUST unknown");
        expectBlocked(eval(r, "NOT_IN_CATALOG", 1, p, item("NOT_IN_CATALOG", true)),
                SlimefunRewardFailure.UNKNOWN_ID, "unknown id rejected");
        expectBlocked(eval(r, "steel_ingot", 1, p, item("steel_ingot", true)),
                SlimefunRewardFailure.INVALID_ID, "lowercase id invalid");
        expectBlocked(eval(r, "", 1, p, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.INVALID_ID, "empty id invalid");
        expectBlocked(eval(r, null, 1, p, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.INVALID_ID, "null id invalid");
        expectBlocked(eval(r, "BAD ID", 1, p, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.INVALID_ID, "space in id invalid");
        expectBlocked(eval(r, "STEEL_INGOT", 0, p, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.INVALID_QUANTITY, "qty 0 invalid");
        expectBlocked(eval(r, "STEEL_INGOT", -1, p, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.INVALID_QUANTITY, "negative qty invalid");
        expectBlocked(eval(r, "STEEL_INGOT", 65, p, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.INVALID_QUANTITY, "qty 65 exceeds bound");
        expectEligible(eval(r, "STEEL_INGOT", 1, p, item("STEEL_INGOT", true)), "qty 1 allowed");
        expectEligible(eval(r, "STEEL_INGOT", 64, p, item("STEEL_INGOT", true)), "qty 64 allowed with maxStack 64");

        ItemProbe toolProbe = new ItemProbe(true, false, false, true, 1, true,
                keyOf("STEEL_MULTI_TOOL"), ridOf("STEEL_MULTI_TOOL"), true, true);
        expectBlocked(eval(r, "STEEL_MULTI_TOOL", 2, p, toolProbe),
                SlimefunRewardFailure.INVALID_QUANTITY, "qty over material maxStack rejected");
        expectEligible(eval(r, "STEEL_MULTI_TOOL", 1, p, toolProbe), "tool qty 1 allowed");
    }

    // 4. Personal research gates: unresearched, profile not loaded, unknown, mapping mismatch.
    private static void testResearchGates(FrozenCatalog catalog) {
        FrozenApproval ap = defaultApproval(catalog);
        SlimefunRewardEligibilityResolver r = new SlimefunRewardEligibilityResolver(catalog, ap, ctx(1));
        PlayerProbe p = readyPlayer();

        expectBlocked(eval(r, "STEEL_INGOT", 4, p, item("STEEL_INGOT", false)),
                SlimefunRewardFailure.NOT_RESEARCHED, "researched=false blocked");
        expectPending(eval(r, "STEEL_INGOT", 4, p, unknownUnlockItem("STEEL_INGOT")),
                SlimefunRewardFailure.RESEARCH_UNKNOWN, "hasUnlocked unreadable pending");

        PlayerProbe noProfile = new PlayerProbe(true, true, true, true, false);
        expectPending(eval(r, "STEEL_INGOT", 4, noProfile, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.PROFILE_NOT_LOADED, "profile not loaded pending");
        expectPending(eval(r, "STEEL_INGOT", 4, noProfile, item("STEEL_INGOT", false)),
                SlimefunRewardFailure.PROFILE_NOT_LOADED, "empty/unloaded profile pending even if unlock false");

        ItemProbe wrongKey = new ItemProbe(true, false, false, true, 64, true,
                "slimefun:some_other_research", ridOf("STEEL_INGOT"), true, true);
        expectBlocked(eval(r, "STEEL_INGOT", 4, p, wrongKey),
                SlimefunRewardFailure.RESEARCH_MAPPING_MISMATCH, "observed research key mismatch");
        ItemProbe wrongId = new ItemProbe(true, false, false, true, 64, true,
                keyOf("STEEL_INGOT"), ridOf("STEEL_INGOT") + 1L, true, true);
        expectBlocked(eval(r, "STEEL_INGOT", 4, p, wrongId),
                SlimefunRewardFailure.RESEARCH_MAPPING_MISMATCH, "observed research id mismatch");
        expectBlocked(eval(r, "STEEL_INGOT", 4, p, noResearchItem()),
                SlimefunRewardFailure.RESEARCH_MAPPING_MISMATCH, "approved research but item reports none");
        ItemProbe unreadableMapping = new ItemProbe(true, false, false, true, 64, true, null, null, false, false);
        expectPending(eval(r, "STEEL_INGOT", 4, p, unreadableMapping),
                SlimefunRewardFailure.RESEARCH_UNKNOWN, "getResearch unreadable pending");

        TreeMap<String, ApprovalEntry> entries = defaultEntries(catalog);
        entries.put("STEEL_INGOT", ApprovalEntry.hasResearch("STEEL_INGOT", true, false,
                keyOf("STEEL_INGOT"), ridOf("STEEL_INGOT")));
        SlimefunRewardEligibilityResolver unverified = new SlimefunRewardEligibilityResolver(catalog, approval(catalog, entries), ctx(1));
        expectBlocked(eval(unverified, "STEEL_INGOT", 4, p, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.RESEARCH_MAPPING_NOT_VERIFIED, "research mapping not verified");
    }

    // 5. No-Research items are denied by default; only explicit Root noResearchApproved unlocks (with loaded profile).
    private static void testNoResearchDefaultDenyAndExplicitRootApproval(FrozenCatalog catalog) {
        PlayerProbe p = readyPlayer();
        SlimefunRewardEligibilityResolver r = new SlimefunRewardEligibilityResolver(catalog, defaultApproval(catalog), ctx(1));

        expectBlocked(eval(r, "BANDAGE", 6, p, noResearchItem()),
                SlimefunRewardFailure.RESEARCH_MAPPING_MISMATCH, "default approval expects research, item has none");

        TreeMap<String, ApprovalEntry> denied = defaultEntries(catalog);
        denied.put("BANDAGE", ApprovalEntry.noResearch("BANDAGE", true, true, false));
        SlimefunRewardEligibilityResolver rDenied = new SlimefunRewardEligibilityResolver(catalog, approval(catalog, denied), ctx(1));
        expectBlocked(eval(rDenied, "BANDAGE", 6, p, noResearchItem()),
                SlimefunRewardFailure.NO_RESEARCH_DEFAULT_DENY, "no-research default deny without explicit Root flag");

        TreeMap<String, ApprovalEntry> approved = defaultEntries(catalog);
        approved.put("BANDAGE", ApprovalEntry.noResearch("BANDAGE", true, true, true));
        SlimefunRewardEligibilityResolver rApproved = new SlimefunRewardEligibilityResolver(catalog, approval(catalog, approved), ctx(1));
        expectEligible(eval(rApproved, "BANDAGE", 6, p, noResearchItem()),
                "no-research explicitly approved by Root with loaded profile");
        PlayerProbe noProfile = new PlayerProbe(true, true, true, true, false);
        expectPending(eval(rApproved, "BANDAGE", 6, noProfile, noResearchItem()),
                SlimefunRewardFailure.PROFILE_NOT_LOADED, "profile not loaded still not selectable for no-research item");
        expectBlocked(eval(rApproved, "BANDAGE", 6, p, item("BANDAGE", true)),
                SlimefunRewardFailure.RESEARCH_MAPPING_MISMATCH, "no-research approval but item has research");

        TreeMap<String, ApprovalEntry> unverified = defaultEntries(catalog);
        unverified.put("BANDAGE", ApprovalEntry.noResearch("BANDAGE", true, false, true));
        SlimefunRewardEligibilityResolver rUnverified = new SlimefunRewardEligibilityResolver(catalog, approval(catalog, unverified), ctx(1));
        expectBlocked(eval(rUnverified, "BANDAGE", 6, p, noResearchItem()),
                SlimefunRewardFailure.RESEARCH_MAPPING_NOT_VERIFIED, "no-research still needs verified mapping decision");

        // Explicit no-research flag for BANDAGE never unlocks another literal item ID.
        expectBlocked(eval(rApproved, "STEEL_INGOT", 4, p, item("STEEL_INGOT", false)),
                SlimefunRewardFailure.NOT_RESEARCHED, "no-research approval does not unlock other IDs");
    }

    // 6. Disabled / world disabled / unavailable / offline / not registered / identity mismatch.
    private static void testDisabledWorldUnavailable(FrozenCatalog catalog) {
        FrozenApproval ap = defaultApproval(catalog);
        SlimefunRewardEligibilityResolver r = new SlimefunRewardEligibilityResolver(catalog, ap, ctx(1));
        PlayerProbe p = readyPlayer();

        ItemProbe disabled = new ItemProbe(true, true, false, true, 64, true,
                keyOf("STEEL_INGOT"), ridOf("STEEL_INGOT"), true, true);
        expectBlocked(eval(r, "STEEL_INGOT", 4, p, disabled),
                SlimefunRewardFailure.ITEM_DISABLED, "disabled SF item blocked");
        ItemProbe disabledWorld = new ItemProbe(true, false, true, true, 64, true,
                keyOf("STEEL_INGOT"), ridOf("STEEL_INGOT"), true, true);
        expectBlocked(eval(r, "STEEL_INGOT", 4, p, disabledWorld),
                SlimefunRewardFailure.WORLD_DISABLED, "item disabled in world blocked");
        PlayerProbe worldOff = new PlayerProbe(true, true, true, false, true);
        expectBlocked(eval(r, "STEEL_INGOT", 4, worldOff, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.WORLD_DISABLED, "world unavailable blocked");
        PlayerProbe sfOff = new PlayerProbe(true, true, false, true, false);
        expectBlocked(eval(r, "STEEL_INGOT", 4, sfOff, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.SLIMEFUN_UNAVAILABLE, "Slimefun not enabled blocked");
        PlayerProbe offline = new PlayerProbe(true, false, true, true, false);
        expectPending(eval(r, "STEEL_INGOT", 4, offline, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.PLAYER_OFFLINE, "offline pending");
        expectPending(eval(r, "STEEL_INGOT", 4, null, null),
                SlimefunRewardFailure.PLAYER_OFFLINE, "null player probe pending");
        PlayerProbe async = new PlayerProbe(false, true, true, true, true);
        expectPending(eval(r, "STEEL_INGOT", 4, async, item("STEEL_INGOT", true)),
                SlimefunRewardFailure.NOT_MAIN_THREAD, "non-main-thread pending");

        expectBlocked(eval(r, "STEEL_INGOT", 4, p, ItemProbe.notFound()),
                SlimefunRewardFailure.ITEM_NOT_REGISTERED, "missing SF registration blocked");
        expectBlocked(eval(r, "STEEL_INGOT", 4, p, null),
                SlimefunRewardFailure.ITEM_NOT_REGISTERED, "null probe blocked");
        ItemProbe badIdentity = new ItemProbe(true, false, false, false, 64, true,
                keyOf("STEEL_INGOT"), ridOf("STEEL_INGOT"), true, true);
        expectBlocked(eval(r, "STEEL_INGOT", 4, p, badIdentity),
                SlimefunRewardFailure.ITEM_IDENTITY_MISMATCH, "template identity mismatch blocked");
    }

    // 7. Missing frozen evidence, stale catalog binding, wrong Slimefun version, no safety approval.
    private static void testMissingApprovalAndVersionBinding(FrozenCatalog catalog, String draftJson) {
        PlayerProbe p = readyPlayer();
        ItemProbe item = item("STEEL_INGOT", true);

        expectBlocked(eval(new SlimefunRewardEligibilityResolver(catalog, null, ctx(1)), "STEEL_INGOT", 4, p, item),
                SlimefunRewardFailure.APPROVAL_MISSING, "missing approval blocked");
        expectBlocked(eval(new SlimefunRewardEligibilityResolver(null, defaultApproval(catalog), ctx(1)), "STEEL_INGOT", 4, p, item),
                SlimefunRewardFailure.CATALOG_MISSING, "missing frozen catalog blocked");
        expectBlocked(eval(new SlimefunRewardEligibilityResolver(null, null, ctx(1)), "STEEL_INGOT", 4, p, item),
                SlimefunRewardFailure.CATALOG_MISSING, "missing catalog dominates missing approval");

        TreeMap<String, ApprovalEntry> entries = defaultEntries(catalog);
        FrozenApproval wrongVersion = new FrozenApproval("approval-test-old", "Legacy4.1.85", catalog.digestSha256(), entries);
        expectBlocked(eval(new SlimefunRewardEligibilityResolver(catalog, wrongVersion, ctx(1)), "STEEL_INGOT", 4, p, item),
                SlimefunRewardFailure.VERSION_MISMATCH, "approval version mismatch blocked");
        FrozenApproval rightVersion = approval(catalog, entries);
        SettlementContext otherRuntime = new SettlementContext(1, "Legacy4.1.87");
        expectBlocked(eval(new SlimefunRewardEligibilityResolver(catalog, rightVersion, otherRuntime), "STEEL_INGOT", 4, p, item),
                SlimefunRewardFailure.VERSION_MISMATCH, "runtime version mismatch blocked");

        FrozenApproval stale = new FrozenApproval("approval-test-stale", SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION,
                "a".repeat(64), entries);
        expectBlocked(eval(new SlimefunRewardEligibilityResolver(catalog, stale, ctx(1)), "STEEL_INGOT", 4, p, item),
                SlimefunRewardFailure.APPROVAL_STALE, "catalog digest mismatch blocked");

        TreeMap<String, ApprovalEntry> unsafe = defaultEntries(catalog);
        unsafe.put("STEEL_INGOT", ApprovalEntry.hasResearch("STEEL_INGOT", false, true,
                keyOf("STEEL_INGOT"), ridOf("STEEL_INGOT")));
        expectBlocked(eval(new SlimefunRewardEligibilityResolver(catalog, approval(catalog, unsafe), ctx(1)),
                        "STEEL_INGOT", 4, p, item),
                SlimefunRewardFailure.SAFETY_NOT_APPROVED, "safetyApproved=false blocked");

        TreeMap<String, ApprovalEntry> missingEntry = defaultEntries(catalog);
        missingEntry.remove("STEEL_INGOT");
        expectBlocked(eval(new SlimefunRewardEligibilityResolver(catalog, approval(catalog, missingEntry), ctx(1)),
                        "STEEL_INGOT", 4, p, item),
                SlimefunRewardFailure.SAFETY_NOT_APPROVED, "catalog id absent from approval blocked");

        // A separate catalog snapshot with a different frozen whitelist produces a different digest.
        String mutatedDraft = draftJson.replace("\"PORTABLE_CRAFTER\": {\"minEra\":0", "\"PORTABLE_CRAFTER\": {\"minEra\":1");
        FrozenCatalog changedCatalog = SlimefunFrozenRewardCatalog.freezeFromDraftJson(mutatedDraft);
        check(!changedCatalog.digestSha256().equals(catalog.digestSha256()), "catalog digest changes with minEra change");
        expectBlocked(eval(new SlimefunRewardEligibilityResolver(changedCatalog, defaultApproval(catalog), ctx(1)),
                        "STEEL_INGOT", 4, p, item),
                SlimefunRewardFailure.APPROVAL_STALE, "approval bound to old catalog digest rejected");
    }

    // 8. Clone identity and quantity verification, including same vanilla material distinct SF IDs.
    private static void testCloneIdentityAndAmount() {
        StackIdentity sfBefore = new StackIdentity(true, "STEEL_INGOT", "STEEL_INGOT", "IRON_INGOT", 1);
        StackIdentity sfAfter = new StackIdentity(true, "STEEL_INGOT", "STEEL_INGOT", "IRON_INGOT", 4);
        CloneCheck ok = SlimefunRewardEligibility.verifyClone(sfBefore, "STEEL_INGOT", sfAfter, 4);
        check(ok.ok() && ok.primaryFailure() == null, "exact clone identity and qty accepted");

        CloneCheck vanillaAfter = SlimefunRewardEligibility.verifyClone(sfBefore, "STEEL_INGOT",
                StackIdentity.vanillaOnly("IRON_INGOT", 4), 4);
        check(!vanillaAfter.ok() && vanillaAfter.primaryFailure() == SlimefunRewardFailure.CLONE_IDENTITY_MISMATCH,
                "vanilla Material lookalike rejected despite same material");

        CloneCheck vanillaBefore = SlimefunRewardEligibility.verifyClone(
                StackIdentity.vanillaOnly("IRON_INGOT", 1), "STEEL_INGOT",
                new StackIdentity(true, "STEEL_INGOT", "STEEL_INGOT", "IRON_INGOT", 4), 4);
        check(!vanillaBefore.ok() && vanillaBefore.primaryFailure() == SlimefunRewardFailure.CLONE_IDENTITY_MISMATCH,
                "vanilla template rejected");

        // Copper dust / gold dust: same vanilla Material (GLOWSTONE_DUST) but distinct exact SF IDs.
        StackIdentity copperBefore = new StackIdentity(true, "COPPER_DUST", "COPPER_DUST", "GLOWSTONE_DUST", 1);
        StackIdentity copperAfter = new StackIdentity(true, "COPPER_DUST", "COPPER_DUST", "GLOWSTONE_DUST", 2);
        StackIdentity goldAfter = new StackIdentity(true, "GOLD_DUST", "GOLD_DUST", "GLOWSTONE_DUST", 2);
        check(SlimefunRewardEligibility.verifyClone(copperBefore, "COPPER_DUST", copperAfter, 2).ok(),
                "COPPER_DUST keeps exact SF id after clone");
        check(SlimefunRewardEligibility.verifyClone(copperBefore, "COPPER_DUST", goldAfter, 2).primaryFailure()
                        == SlimefunRewardFailure.CLONE_IDENTITY_MISMATCH,
                "GOLD_DUST clone cannot substitute for COPPER_DUST even with same vanilla material");
        StackIdentity goldBefore = new StackIdentity(true, "GOLD_DUST", "GOLD_DUST", "GLOWSTONE_DUST", 1);
        check(SlimefunRewardEligibility.verifyClone(goldBefore, "GOLD_DUST", goldAfter, 2).ok(),
                "GOLD_DUST keeps exact SF id after clone");
        check(!copperBefore.itemId().equals(goldBefore.itemId()) && copperBefore.materialName().equals(goldBefore.materialName()),
                "same material distinct SF IDs remain distinguishable");

        StackIdentity wrongAmount = new StackIdentity(true, "STEEL_INGOT", "STEEL_INGOT", "IRON_INGOT", 3);
        CloneCheck amount = SlimefunRewardEligibility.verifyClone(sfBefore, "STEEL_INGOT", wrongAmount, 4);
        check(!amount.ok() && amount.primaryFailure() == SlimefunRewardFailure.CLONE_AMOUNT_MISMATCH,
                "clone amount mismatch rejected");
        check(amount.failures().size() == 1, "identity still valid so only amount failure recorded");
        CloneCheck zero = SlimefunRewardEligibility.verifyClone(sfBefore, "STEEL_INGOT", sfAfter, 0);
        check(!zero.ok() && zero.primaryFailure() == SlimefunRewardFailure.CLONE_AMOUNT_MISMATCH,
                "invalid expected qty rejected");
        CloneCheck wrongLookup = SlimefunRewardEligibility.verifyClone(sfBefore, "STEEL_INGOT",
                new StackIdentity(true, "STEEL_INGOT", "GOLD_INGOT", "IRON_INGOT", 4), 4);
        check(!wrongLookup.ok() && wrongLookup.primaryFailure() == SlimefunRewardFailure.CLONE_IDENTITY_MISMATCH,
                "getByItem lookup ID mismatch rejected");
    }

    // 9. Mixed groups are atomic: every SF line must pass; one failure blocks the whole option.
    private static void testMixedGroupAtomicity(FrozenCatalog catalog) {
        FrozenApproval ap = defaultApproval(catalog);
        SlimefunRewardEligibilityResolver r = new SlimefunRewardEligibilityResolver(catalog, ap, ctx(2));
        PlayerProbe p = readyPlayer();

        Map<String, ItemProbe> probes = new HashMap<>();
        probes.put("STEEL_INGOT", item("STEEL_INGOT", true));
        probes.put("COPPER_WIRE", item("COPPER_WIRE", true));
        probes.put("BATTERY", item("BATTERY", true));
        probes.put("ADVANCED_CIRCUIT_BOARD", item("ADVANCED_CIRCUIT_BOARD", false));
        Function<String, ItemProbe> lookup = probes::get;

        GroupRequest allOk = new GroupRequest("c9_35_parts", List.of(
                sf("STEEL_INGOT", 4), sf("COPPER_WIRE", 8), vanilla("COPPER_INGOT", 16)));
        GroupVerdict ok = r.evaluateGroup(allOk, p, lookup);
        check(ok.applicable() && ok.selectable() && ok.displayState() == DisplayState.ELIGIBLE,
                "mixed group all SF eligible");
        check(ok.slimefunLineCount() == 2 && ok.slimefunVerdicts().size() == 2, "two SF lines evaluated");
        check(ok.primaryFailure() == null && ok.failures().isEmpty(), "no group failure");

        GroupRequest oneLocked = new GroupRequest("g_mixed_fail", List.of(
                sf("STEEL_INGOT", 4), sf("ADVANCED_CIRCUIT_BOARD", 1), vanilla("COPPER_INGOT", 16)));
        GroupVerdict bad = r.evaluateGroup(oneLocked, p, lookup);
        check(!bad.selectable() && bad.displayState() == DisplayState.BLOCKED, "one unresearched SF blocks whole group");
        check(bad.primaryFailure() == SlimefunRewardFailure.NOT_RESEARCHED, "group primary failure from failing SF line");
        check(bad.slimefunVerdicts().size() == 2, "all SF lines still reported for diagnostics");
        check(bad.slimefunVerdicts().get(0).selectable() && !bad.slimefunVerdicts().get(1).selectable(),
                "eligible line cannot bypass atomic all-or-nothing");

        GroupRequest pendingOnly = new GroupRequest("g_pending", List.of(
                sf("STEEL_INGOT", 4), sf("BATTERY", 4)));
        Map<String, ItemProbe> pendingProbes = new HashMap<>(probes);
        pendingProbes.put("BATTERY", unknownUnlockItem("BATTERY"));
        GroupVerdict pending = r.evaluateGroup(pendingOnly, p, pendingProbes::get);
        check(!pending.selectable() && pending.displayState() == DisplayState.PENDING_RECHECK,
                "group with only pending SF line shows pending recheck");
        check(pending.primaryFailure() == SlimefunRewardFailure.RESEARCH_UNKNOWN, "pending group failure code");

        GroupRequest pendingAndBlocked = new GroupRequest("g_pending_blocked", List.of(
                sf("BATTERY", 4), sf("ADVANCED_CIRCUIT_BOARD", 1)));
        GroupVerdict pb = r.evaluateGroup(pendingAndBlocked, p, pendingProbes::get);
        check(!pb.selectable() && pb.displayState() == DisplayState.BLOCKED,
                "pending plus blocked group is blocked");

        GroupRequest withOtherTyped = new GroupRequest("g_other", List.of(
                sf("STEEL_INGOT", 4), otherTyped("CAMP_RESET_COUPON", 1)));
        GroupVerdict other = r.evaluateGroup(withOtherTyped, p, lookup);
        check(!other.selectable() && other.primaryFailure() == SlimefunRewardFailure.UNSUPPORTED_TYPED_KIND,
                "SF mixed with other typed kind fails closed");

        GroupRequest vanillaOnly = new GroupRequest("c1_10_light", List.of(
                vanilla("IRON_INGOT", 8), vanilla("LANTERN", 12)));
        GroupVerdict vo = r.evaluateGroup(vanillaOnly, p, lookup);
        check(!vo.applicable() && !vo.selectable() && vo.displayState() == DisplayState.NOT_APPLICABLE
                && vo.failures().isEmpty(), "pure vanilla option not applicable to SF resolver");

        GroupRequest otherOnly = new GroupRequest("c1_35_camp", List.of(otherTyped("CAMP_RESET_COUPON", 1)));
        GroupVerdict oo = r.evaluateGroup(otherOnly, p, lookup);
        check(!oo.applicable() && oo.displayState() == DisplayState.NOT_APPLICABLE, "other typed only not applicable");

        GroupVerdict empty = r.evaluateGroup(new GroupRequest("empty", List.of()), p, lookup);
        check(!empty.selectable() && empty.primaryFailure() == SlimefunRewardFailure.GROUP_EMPTY, "empty group blocked");
        List<RewardLine> tooMany = new ArrayList<>();
        for (int i = 0; i < 17; i++) tooMany.add(vanilla("IRON_INGOT", 1));
        GroupVerdict large = r.evaluateGroup(new GroupRequest("large", tooMany), p, lookup);
        check(!large.selectable() && large.primaryFailure() == SlimefunRewardFailure.GROUP_TOO_LARGE, "too many lines blocked");

        GroupRequest duplicate = new GroupRequest("dup", List.of(sf("STEEL_INGOT", 1), sf("STEEL_INGOT", 2)));
        check(r.evaluateGroup(duplicate, p, lookup).primaryFailure() == SlimefunRewardFailure.DUPLICATE_SLIMEFUN_ID,
                "duplicate SF ID rejected");

        GroupRequest badLine = new GroupRequest("bad_line", Arrays.asList(sf("STEEL_INGOT", 4), null));
        check(r.evaluateGroup(badLine, p, lookup).primaryFailure() == SlimefunRewardFailure.INVALID_REWARD_LINE,
                "null reward line rejected");

        GroupRequest badVanillaQty = new GroupRequest("bad_vanilla", List.of(sf("STEEL_INGOT", 4), vanilla("IRON_INGOT", 0)));
        check(r.evaluateGroup(badVanillaQty, p, lookup).primaryFailure() == SlimefunRewardFailure.INVALID_QUANTITY,
                "invalid vanilla line qty blocks atomic group");

        GroupRequest badSfId = new GroupRequest("bad_sf_id", List.of(sf("steel_ingot", 4)));
        check(r.evaluateGroup(badSfId, p, lookup).primaryFailure() == SlimefunRewardFailure.INVALID_ID,
                "malformed SF ID blocks group");

        GroupRequest throwingProbe = new GroupRequest("throws", List.of(sf("STEEL_INGOT", 4)));
        Function<String, ItemProbe> throwing = id -> { throw new IllegalStateException("probe fault"); };
        GroupVerdict tv = r.evaluateGroup(throwingProbe, p, throwing);
        check(!tv.selectable() && tv.primaryFailure() == SlimefunRewardFailure.ITEM_NOT_REGISTERED,
                "probe exception fails closed as unregistered");
    }

    // 10. Preview is tokenless/read-only, marks pending as 待核对, and never removes other valid choices.
    private static void testPreviewAndRecheckSemantics(FrozenCatalog catalog) {
        TreeMap<String, ApprovalEntry> entries = defaultEntries(catalog);
        entries.put("BANDAGE", ApprovalEntry.noResearch("BANDAGE", true, true, true));
        FrozenApproval ap = approval(catalog, entries);
        SlimefunRewardEligibilityResolver r = new SlimefunRewardEligibilityResolver(catalog, ap, ctx(2));
        PlayerProbe ready = readyPlayer();

        List<GroupRequest> options = List.of(
                new GroupRequest("sf_unlocked", List.of(sf("STEEL_INGOT", 4), vanilla("IRON_INGOT", 12))),
                new GroupRequest("sf_locked", List.of(sf("COPPER_WIRE", 8))),
                new GroupRequest("sf_pending", List.of(sf("BATTERY", 4))),
                new GroupRequest("sf_no_research", List.of(sf("BANDAGE", 6))),
                new GroupRequest("vanilla_only", List.of(vanilla("IRON_INGOT", 8), vanilla("LANTERN", 12))));

        Map<String, ItemProbe> probes = new HashMap<>();
        probes.put("STEEL_INGOT", item("STEEL_INGOT", true));
        probes.put("COPPER_WIRE", item("COPPER_WIRE", false));
        probes.put("BATTERY", unknownUnlockItem("BATTERY"));
        probes.put("BANDAGE", noResearchItem());

        PreviewResult preview = r.preview(options, ready, probes::get);
        check(preview.options().size() == 5, "preview reports every option");
        check(preview.eligibleOptionIds().equals(List.of("sf_unlocked", "sf_no_research")),
                "eligible options kept: " + preview.eligibleOptionIds());
        check(preview.blockedOptionIds().equals(List.of("sf_locked")), "unresearched option blocked");
        check(preview.pendingOptionIds().equals(List.of("sf_pending")), "unknown research option shown pending");
        check(preview.notApplicableOptionIds().equals(List.of("vanilla_only")), "vanilla option delegated not blocked");

        // Offline preview shows all SF options as pending recheck and never turns vanilla choices into losses.
        PlayerProbe offline = new PlayerProbe(true, false, true, true, false);
        PreviewResult offlinePreview = r.preview(options, offline, probes::get);
        check(offlinePreview.eligibleOptionIds().isEmpty(), "offline has no selectable SF option");
        check(offlinePreview.pendingOptionIds().containsAll(List.of("sf_unlocked", "sf_locked", "sf_pending", "sf_no_research")),
                "offline SF options displayed pending recheck, not silently lost");
        check(offlinePreview.notApplicableOptionIds().equals(List.of("vanilla_only")),
                "offline vanilla option still belongs to vanilla path");
        for (var opt : offlinePreview.options()) {
            if (!"vanilla_only".equals(opt.optionId())) {
                check(opt.verdict().primaryFailure() == SlimefunRewardFailure.PLAYER_OFFLINE,
                        "offline primary failure for " + opt.optionId());
            }
        }

        // Preview twice is deterministic and side-effect free (no probe caching across calls inside resolver).
        PreviewResult again = r.preview(options, ready, probes::get);
        check(again.eligibleOptionIds().equals(preview.eligibleOptionIds()), "preview repeatable");
    }
}
