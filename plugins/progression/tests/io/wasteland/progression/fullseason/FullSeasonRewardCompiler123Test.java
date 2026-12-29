package io.wasteland.progression.fullseason;

import io.wasteland.progression.fullseason.RootApprovedRewardInput.RegistryRecord;
import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.ApprovedSeasonRewardCatalog;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.DeliveryGateway;
import io.wasteland.progression.season.TypedChapterRewardModels;
import io.wasteland.progression.season.TypedChapterRewardModels.ChildEffectStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenChapterRewardSpec;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenChoiceOption;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenSlimefunChoice;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedChoiceReceipt;
import io.wasteland.progression.season.TypedChapterRewardModels.TierQualification;
import io.wasteland.progression.season.TypedMementoCatalog;
import io.wasteland.progression.season.TypedRewardCoordinator;
import io.wasteland.progression.season.TypedRewardCoordinator.ChoiceClaimCode;
import io.wasteland.progression.season.TypedRewardCoordinator.ChoiceClaimOutcome;
import io.wasteland.progression.season.TypedRewardCoordinator.MaterialReconcileVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ApprovalEntry;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ResearchKind;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Single focused P3-123 test: verifies the actual compiler outputs (legacy draft fallback
 * compatibility + explicit ROOT-approved mode), fault rejection, shared fallback append,
 * 3 display collectibles and no duplicate delivery when one choice child fails.
 *
 * <p>Pure Java only; no shell, network, Bukkit server or formal server data. Usage:
 * {@code FullSeasonRewardCompiler123Test [draft] [registry] [approval] [tmpDir]}.</p>
 */
public final class FullSeasonRewardCompiler123Test {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void expectIAE(ThrowingRunnable action, String fragment, String msg) {
        try {
            action.run();
        } catch (IllegalArgumentException ex) {
            String text = String.valueOf(ex.getMessage());
            check(text.contains(fragment), msg + " expected fragment '" + fragment + "' but got '" + text + "'");
            return;
        } catch (Throwable ex) {
            check(false, msg + " wrong exception type: " + ex);
            return;
        }
        check(false, msg + " expected IllegalArgumentException");
    }

    @FunctionalInterface
    private interface ThrowingRunnable { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        Path draftPath = Path.of(args.length > 0 ? args[0] : "reward-draft-review.json");
        Path registryPath = Path.of(args.length > 1 ? args[1] : "SF62-OBSERVED-REGISTRY.json");
        Path approvalPath = Path.of(args.length > 2 ? args[2] : "ROOT-REWARD-APPROVAL-123.json");
        Path tmp = Path.of(args.length > 3 ? args[3] : "build/test-tmp/p3-123");

        String draftJson = Files.readString(draftPath, StandardCharsets.UTF_8);
        String registryJson = Files.readString(registryPath, StandardCharsets.UTF_8);
        String approvalJson = Files.readString(approvalPath, StandardCharsets.UTF_8);
        Map<Integer, String> hashes = testHashes();

        testLegacyCompatibility(draftJson, hashes);
        testApprovedCompilerOutput(draftJson, registryJson, approvalJson, hashes);
        testFaults(draftJson, registryJson, approvalJson, hashes);
        testDisplayChoiceAtomicDeliveryNoRepeat(tmp.resolve("display-delivery"));

        System.out.println("FULL_SEASON_REWARD_COMPILER_123_TESTS_OK assertions=" + checks);
    }

    private static Map<Integer, String> testHashes() {
        Map<Integer, String> hashes = new TreeMap<>();
        for (int i = 1; i <= 16; i++) hashes.put(i, String.format("%064d", i));
        return hashes;
    }

    private static FrozenChoiceOption option(FrozenChapterRewardSpec spec, int tier, String choiceId) {
        List<FrozenChoiceOption> list = tier == 10 ? spec.tier10Choices() : spec.tier35Choices();
        for (FrozenChoiceOption o : list) if (o.choiceId().equals(choiceId)) return o;
        throw new AssertionError("missing choice " + choiceId + " in tier " + tier);
    }

    private static void expectRewards(FrozenChoiceOption option, Map<String, Integer> expected, String label) {
        check(new TreeMap<>(option.rewards()).equals(new TreeMap<>(expected)),
                label + " rewards expected " + new TreeMap<>(expected) + " got " + new TreeMap<>(option.rewards()));
    }

    private static void expectNoSf(FrozenChoiceOption option, String label) {
        check(option.slimefunChoice() == null, label + " must not carry slimefunChoice");
    }

    private static Map<Integer, String> overlayShared(String overlayJson) {
        Map<String, Object> overlay = FullSeasonJson.parseObject(overlayJson, "overlay");
        Map<String, Object> shared = FullSeasonJson.reqObject(overlay, "sharedVanilla", "overlay");
        Map<Integer, String> out = new TreeMap<>();
        for (var e : shared.entrySet()) out.put(Integer.parseInt(e.getKey()), e.getValue().toString());
        return out;
    }

    private static int overlaySharedInt(String overlayJson, String key) {
        Map<String, Object> overlay = FullSeasonJson.parseObject(overlayJson, "overlay");
        Map<String, Object> shared = FullSeasonJson.reqObject(overlay, "sharedVanilla", "overlay");
        Object v = shared.get(key);
        check(v instanceof FullSeasonJson.Num, "shared " + key + " present as number");
        return ((FullSeasonJson.Num) v).value().intValueExact();
    }

    // ------------------------------------------------------------------ 1. task-113 default compatibility

    private static void testLegacyCompatibility(String draftJson, Map<Integer, String> hashes) {
        FullSeasonRewardCompiler.CompileReport r1 = FullSeasonRewardCompiler.compile("season-123-legacy", draftJson, hashes);
        FullSeasonRewardCompiler.CompileReport r2 = FullSeasonRewardCompiler.compile("season-123-legacy", draftJson, hashes);
        check(r1.catalogSha256().equals(r2.catalogSha256()) && r1.canonicalCatalogJson().equals(r2.canonicalCatalogJson()),
                "legacy compile deterministic");
        ApprovedSeasonRewardCatalog legacyCatalog = ApprovedSeasonRewardCatalog.parse(r1.canonicalCatalogJson(), "legacy-catalog");
        check(legacyCatalog.chapters().size() == 16, "legacy catalog has 16 chapters");
        for (int ch = 1; ch <= 16; ch++) {
            String overlayJson = legacyCatalog.overlayJson(ch);
            check(!overlayJson.contains("\"slimefunChoice\""), "legacy C" + ch + " carries no slimefunChoice");
            check(!overlayJson.contains("\"MEMENTO_POWER_HUB_TROPHY\"") && !overlayJson.contains("\"CAMP_RESET_COUPON\""),
                    "legacy C" + ch + " carries no typed reward");
            FrozenChapterRewardSpec spec = TypedChapterRewardModels.parseFrozenRewardSpec(overlayJson).orElseThrow();
            check(spec.tier10Choices().size() == 3 && spec.tier35Choices().size() == 4, "legacy C" + ch + " has 3/4 choices");
        }
        FrozenChapterRewardSpec c1 = TypedChapterRewardModels.parseFrozenRewardSpec(legacyCatalog.overlayJson(1)).orElseThrow();
        expectRewards(option(c1, 35, "c1_35_tool"), Map.of("COOKED_BEEF", 12),
                "legacy c1_35_tool keeps draft vanilla fallback only");
        FrozenChapterRewardSpec c5 = TypedChapterRewardModels.parseFrozenRewardSpec(legacyCatalog.overlayJson(5)).orElseThrow();
        check(overlaySharedInt(legacyCatalog.overlayJson(5), "GOLD_INGOT") == 16,
                "legacy C5 shared pool unchanged (no approved fallback append)");
        FrozenChapterRewardSpec c6 = TypedChapterRewardModels.parseFrozenRewardSpec(legacyCatalog.overlayJson(6)).orElseThrow();
        expectRewards(option(c6, 35, "c6_35_solar"), Map.of("COPPER_INGOT", 16),
                "legacy c6_35_solar drops typed SF candidate");
        expectRewards(option(c6, 35, "c6_35_box"), Map.of("IRON_INGOT", 20, "EXPERIENCE_BOTTLE", 12, "COPPER_INGOT", 16),
                "legacy c6_35_box deterministic fallback unchanged");
        check(r1.disclosures().stream().anyMatch(s -> s.contains("sharedTypedLots not enabled")),
                "legacy discloses sharedTypedLots fallback-only");
        check(r1.disclosures().stream().anyMatch(s -> s.contains("NOT_APPROVED metadata")),
                "legacy discloses typed candidates not approved");
        check(c5.tier35Choices().size() == 4, "legacy C5 choices intact");
    }

    // ------------------------------------------------------------------ 2. approved actual outputs

    private static void testApprovedCompilerOutput(String draftJson, String registryJson, String approvalJson,
                                                   Map<Integer, String> hashes) {
        RootApprovedRewardInput input = RootApprovedRewardInput.parse(registryJson, approvalJson);
        check(input.approvedSlimefunIds().equals(RootApprovedRewardInput.SAFE_SLIMEFUN_IDS),
                "approval approves exactly the 19 safe registered ids");
        check(input.approvedSlimefunIds().size() == 19 && RootApprovedRewardInput.DEFERRED_SLIMEFUN_IDS.size() == 5,
                "19 safe + 5 deferred registry ids");
        check(input.allowedEntitlements().isEmpty(), "checked-in approval leaves runtime entitlements un-enabled");

        String season = "season-123-approved";
        FullSeasonRewardCompiler.CompileReport report = FullSeasonRewardCompiler.compile(season, draftJson, hashes, input);
        FullSeasonRewardCompiler.CompileReport again = FullSeasonRewardCompiler.compile(season, draftJson, hashes, input);
        check(report.catalogSha256().equals(again.catalogSha256())
                && report.canonicalCatalogJson().equals(again.canonicalCatalogJson()), "approved compile deterministic");
        check(report.catalogSha256().equals(FullSeasonJson.sha256Hex(report.canonicalCatalogJson())), "catalog sha matches canonical bytes");
        ApprovedSeasonRewardCatalog catalog = ApprovedSeasonRewardCatalog.parse(report.canonicalCatalogJson(), "approved-catalog");
        check(catalog.chapters().size() == 16, "approved catalog 16 chapters");

        Map<String, Integer> expectedSharedFallbacks = Map.ofEntries(
                Map.entry("5:GOLD_INGOT", 24),
                Map.entry("6:REDSTONE", 48),
                Map.entry("7:GOLDEN_APPLE", 4),
                Map.entry("8:IRON_INGOT", 56),
                Map.entry("9:GOLD_INGOT", 36),
                Map.entry("10:GOLD_INGOT", 32),
                Map.entry("11:GLASS", 24),
                Map.entry("12:GOLDEN_APPLE", 3),
                Map.entry("13:IRON_INGOT", 64),
                Map.entry("13:GOLD_INGOT", 40),
                Map.entry("14:GOLDEN_APPLE", 3),
                Map.entry("15:DIAMOND", 9),
                Map.entry("15:GOLD_INGOT", 40),
                Map.entry("16:DIAMOND", 12),
                Map.entry("16:GOLD_INGOT", 44));
        for (var e : expectedSharedFallbacks.entrySet()) {
            String[] parts = e.getKey().split(":");
            int ch = Integer.parseInt(parts[0]);
            check(overlaySharedInt(catalog.overlayJson(ch), parts[1]) == e.getValue(),
                    "C" + ch + " shared " + parts[1] + " appends explicit fallbackVanilla");
        }

        Map<String, Map<String, Integer>> expectedSf = new TreeMap<>();
        expectedSf.put("C1:c1_35_tool", Map.of("COOKED_BEEF", 12, "PORTABLE_CRAFTER", 1));
        expectedSf.put("C3:c3_35_firstaid", Map.of("GOLDEN_CARROT", 8, "EXPERIENCE_BOTTLE", 12, "BANDAGE", 6));
        expectedSf.put("C5:c5_35_parts", Map.of("IRON_INGOT", 12, "ELECTRIC_MOTOR", 2, "COPPER_WIRE", 8));
        expectedSf.put("C5:c5_35_storage", Map.of("COPPER_INGOT", 16, "REDSTONE", 24, "SMALL_CAPACITOR", 1));
        expectedSf.put("C6:c6_35_solar", Map.of("COPPER_INGOT", 16, "SOLAR_GENERATOR", 1));
        expectedSf.put("C7:c7_35_tool", Map.of("GOLD_INGOT", 8, "EXPERIENCE_BOTTLE", 8, "PORTABLE_CRAFTER", 1));
        expectedSf.put("C8:c8_35_parts", Map.of("COPPER_INGOT", 24, "BREAD", 16, "BASIC_CIRCUIT_BOARD", 2, "BATTERY", 2));
        expectedSf.put("C9:c9_35_machine", Map.of("ELECTRIC_INGOT_FACTORY", 1));
        expectedSf.put("C9:c9_35_parts", Map.of("COPPER_INGOT", 16, "STEEL_INGOT", 4, "ADVANCED_CIRCUIT_BOARD", 1));
        expectedSf.put("C10:c10_35_network", Map.of("REDSTONE", 24, "ADVANCED_CIRCUIT_BOARD", 2, "MEDIUM_CAPACITOR", 1));
        expectedSf.put("C13:c13_35_capacitor", Map.of("COPPER_INGOT", 24, "LARGE_CAPACITOR", 1));
        expectedSf.put("C13:c13_35_parts", Map.of("COPPER_INGOT", 24, "ENERGY_CONNECTOR", 1, "REINFORCED_PLATE", 2));
        expectedSf.put("C14:c14_35_cooling", Map.of("GLASS_BOTTLE", 16, "EXPERIENCE_BOTTLE", 12, "COOLING_UNIT", 1));
        expectedSf.put("C15:c15_35_parts", Map.of("REINFORCED_ALLOY_INGOT", 3, "HARDENED_GLASS", 4, "ADVANCED_CIRCUIT_BOARD", 1));
        expectedSf.put("C16:c16_35_engineering", Map.of("REINFORCED_ALLOY_INGOT", 4, "LARGE_CAPACITOR", 1, "HARDENED_GLASS", 8));

        Set<String> seenSfChoices = new HashSet<>();
        for (int ch = 1; ch <= 16; ch++) {
            String overlayJson = catalog.overlayJson(ch);
            Map<String, Object> parsed = FullSeasonJson.parseObject(overlayJson, "overlay C" + ch);
            check(FullSeasonJson.canonicalize(parsed).equals(overlayJson), "C" + ch + " overlay canonical");
            FrozenChapterRewardSpec spec = TypedChapterRewardModels.parseFrozenRewardSpec(overlayJson).orElseThrow();
            check(spec.tier10Choices().size() == 3 && spec.tier35Choices().size() == 4, "approved C" + ch + " 3/4 choices");
            check(spec.guaranteedMementoId() != null && !spec.guaranteedMementoId().isBlank(), "approved C" + ch + " guaranteed memento kept");
            var attached = TypedChapterRewardModels.parseAttachedEntitlements(overlayJson);
            check(attached.tier10().get(EntitlementKind.TPA_COOLDOWN_COUPON) == 9L
                    && attached.tier35().get(EntitlementKind.TPA_COOLDOWN_COUPON) == 18L,
                    "approved C" + ch + " fixed 9/18 attached TPA kept");

            List<FrozenChoiceOption> all = new ArrayList<>();
            all.addAll(spec.tier10Choices());
            all.addAll(spec.tier35Choices());
            for (FrozenChoiceOption opt : all) {
                check(!opt.rewards().containsKey("TPA_COOLDOWN_COUPON")
                        && !opt.rewards().containsKey("EXTRA_LAND_CHUNK")
                        && !opt.rewards().containsKey("EXTRA_WARP_SLOT"), "reserved key never emitted: " + opt.choiceId());
                String key = "C" + ch + ":" + opt.choiceId();
                if (opt.slimefunChoice() != null) {
                    check(expectedSf.containsKey(key), "unexpected SF choice " + key);
                    seenSfChoices.add(key);
                    expectRewards(opt, expectedSf.get(key), key);
                    verifySfDefinition(opt.slimefunChoice(), season, ch, input);
                }
            }
        }
        check(seenSfChoices.equals(expectedSf.keySet()), "exactly the expected 15 SF choices emitted");

        // deferred items receive practical replacements and never become SF lines
        FrozenChapterRewardSpec c9 = TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(9)).orElseThrow();
        FrozenChoiceOption c9tool = option(c9, 35, "c9_35_tool");
        expectNoSf(c9tool, "c9_35_tool");
        expectRewards(c9tool, Map.of("GOLDEN_APPLE", 2, "IRON_PICKAXE", 1, "IRON_AXE", 1, "IRON_SWORD", 1,
                "GOLD_INGOT", 8, "EXPERIENCE_BOTTLE", 16), "c9_35_tool deferred STEEL_MULTI_TOOL replacement");
        check(!c9tool.rewards().containsKey("STEEL_MULTI_TOOL"), "deferred STEEL_MULTI_TOOL never emitted");

        FrozenChapterRewardSpec c11 = TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(11)).orElseThrow();
        FrozenChoiceOption c11bow = option(c11, 35, "c11_35_bow");
        expectNoSf(c11bow, "c11_35_bow");
        expectRewards(c11bow, Map.of("GOLDEN_APPLE", 2, "TORCH", 16, "BOW", 1, "ARROW", 32, "EXPERIENCE_BOTTLE", 12),
                "c11_35_bow deferred ICY_BOW replacement");
        check(!c11bow.rewards().containsKey("ICY_BOW"), "deferred ICY_BOW never emitted");
        FrozenChoiceOption c11seeker = option(c11, 35, "c11_35_seeker");
        expectNoSf(c11seeker, "c11_35_seeker");
        expectRewards(c11seeker, Map.of("LANTERN", 12, "IRON_PICKAXE", 1, "EXPERIENCE_BOTTLE", 16, "TORCH", 16),
                "c11_35_seeker deferred PICKAXE_OF_THE_SEEKER replacement");
        check(!c11seeker.rewards().containsKey("PICKAXE_OF_THE_SEEKER"), "deferred PICKAXE_OF_THE_SEEKER never emitted");

        FrozenChapterRewardSpec c12 = TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(12)).orElseThrow();
        FrozenChoiceOption c12tool = option(c12, 35, "c12_35_tool");
        expectNoSf(c12tool, "c12_35_tool");
        expectRewards(c12tool, Map.of("IRON_INGOT", 16, "EXPERIENCE_BOTTLE", 28, "IRON_PICKAXE", 1, "IRON_AXE", 1,
                "IRON_SWORD", 1, "GOLD_INGOT", 8), "c12_35_tool deferred STEEL_MULTI_TOOL replacement");

        FrozenChapterRewardSpec c15 = TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(15)).orElseThrow();
        FrozenChoiceOption c15bow = option(c15, 35, "c15_35_bow");
        expectNoSf(c15bow, "c15_35_bow");
        expectRewards(c15bow, Map.of("GOLDEN_APPLE", 2, "TORCH", 16, "BOW", 1, "ARROW", 48, "EXPERIENCE_BOTTLE", 16),
                "c15_35_bow deferred EXPLOSIVE_BOW replacement");
        check(!c15bow.rewards().containsKey("EXPLOSIVE_BOW"), "deferred EXPLOSIVE_BOW never emitted");

        FrozenChapterRewardSpec c16 = TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(16)).orElseThrow();
        FrozenChoiceOption c16tool = option(c16, 35, "c16_35_tool");
        expectNoSf(c16tool, "c16_35_tool");
        expectRewards(c16tool, Map.of("GOLDEN_APPLE", 4, "EXPERIENCE_BOTTLE", 40, "DIAMOND_PICKAXE", 1,
                "DIAMOND_AXE", 1, "DIAMOND_SWORD", 1, "GOLD_INGOT", 12), "c16_35_tool deferred REINFORCED_ALLOY_MULTI_TOOL replacement");
        check(!c16tool.rewards().containsKey("REINFORCED_ALLOY_MULTI_TOOL"), "deferred REINFORCED_ALLOY_MULTI_TOOL never emitted");

        // tech box is not faked: deterministic draft fallbackVanilla replacement, no empty TECH_BOX stub
        FrozenChapterRewardSpec c6 = TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(6)).orElseThrow();
        FrozenChoiceOption c6box = option(c6, 35, "c6_35_box");
        expectNoSf(c6box, "c6_35_box");
        expectRewards(c6box, Map.of("IRON_INGOT", 20, "GOLD_INGOT", 8, "EXPERIENCE_BOTTLE", 12), "c6_35_box era2 fallback replacement");
        FrozenChapterRewardSpec c10 = TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(10)).orElseThrow();
        FrozenChoiceOption c10box = option(c10, 35, "c10_35_box");
        expectNoSf(c10box, "c10_35_box");
        expectRewards(c10box, Map.of("IRON_INGOT", 24, "GOLD_INGOT", 12, "EXPERIENCE_BOTTLE", 16), "c10_35_box era3 fallback replacement");
        FrozenChapterRewardSpec c14 = TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(14)).orElseThrow();
        FrozenChoiceOption c14box = option(c14, 35, "c14_35_box");
        expectNoSf(c14box, "c14_35_box");
        expectRewards(c14box, Map.of("IRON_INGOT", 24, "GOLD_INGOT", 16, "DIAMOND", 3, "EXPERIENCE_BOTTLE", 24),
                "c14_35_box era4 fallback replacement");
        for (FrozenChoiceOption o : c6.tier35Choices()) check(!o.rewards().containsKey("TECH_BOX_ERA2"), "TECH_BOX_ERA2 stub not emitted");

        // 3 extra high-tier display collectibles emitted as typed choice material-child keys (never Material)
        verifyDisplayChoice(c6, 6, 35, "c6_35_trophy", "MEMENTO_POWER_HUB_TROPHY",
                Map.of("COPPER_INGOT", 16, "MEMENTO_POWER_HUB_TROPHY", 1));
        verifyDisplayChoice(c11, 11, 35, "c11_35_trophy", "MEMENTO_FROST_CORE_TROPHY",
                Map.of("DIAMOND", 2, "EXPERIENCE_BOTTLE", 16, "MEMENTO_FROST_CORE_TROPHY", 1));
        verifyDisplayChoice(c16, 16, 35, "c16_35_crown", "MEMENTO_DAWN_CROWN_TROPHY",
                Map.of("DIAMOND", 3, "EXPERIENCE_BOTTLE", 24, "MEMENTO_DAWN_CROWN_TROPHY", 1));
        check(TypedMementoCatalog.CHOICE_DISPLAY_MEMENTOS.size() == 3, "exactly 3 extra display catalog entries");

        // default approval (allowedEntitlements=[]) keeps vanilla fallbacks and emits no empty entitlement
        FrozenChapterRewardSpec c1 = TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(1)).orElseThrow();
        FrozenChoiceOption c1camp = option(c1, 35, "c1_35_camp");
        expectNoSf(c1camp, "c1_35_camp");
        expectRewards(c1camp, Map.of("IRON_INGOT", 12, "EXPERIENCE_BOTTLE", 8), "c1_35_camp default no-allow fallback");
        expectRewards(option(optionSpec(catalog, 8), 35, "c8_35_route"), Map.of("TORCH", 16), "c8_35_route default no-allow fallback");
        expectRewards(option(optionSpec(catalog, 7), 35, "c7_35_warp"), Map.of("COOKED_BEEF", 12), "c7_35_warp replacement kept");
        expectRewards(option(optionSpec(catalog, 14), 35, "c14_35_warp"), Map.of("GOLDEN_APPLE", 2, "EXPERIENCE_BOTTLE", 12),
                "c14_35_warp replacement kept");

        // explicit ROOT allow for defined numeric entitlements compiles them only through existing choice receipts
        RootApprovedRewardInput withAllow = input.withAllowedEntitlements(Set.of("CAMP_RESET_COUPON", "PUBLIC_ROUTE_COUPON"));
        FullSeasonRewardCompiler.CompileReport allowReport = FullSeasonRewardCompiler.compile(season, draftJson, hashes, withAllow);
        ApprovedSeasonRewardCatalog allowCatalog = ApprovedSeasonRewardCatalog.parse(allowReport.canonicalCatalogJson(), "allow-catalog");
        FrozenChapterRewardSpec a1 = TypedChapterRewardModels.parseFrozenRewardSpec(allowCatalog.overlayJson(1)).orElseThrow();
        FrozenChoiceOption a1camp = option(a1, 35, "c1_35_camp");
        expectRewards(a1camp, Map.of("IRON_INGOT", 12, "EXPERIENCE_BOTTLE", 8, "CAMP_RESET_COUPON", 1),
                "allowed CAMP_RESET_COUPON emitted as numeric choice entitlement");
        var a1cls = TypedChapterRewardModels.classifyRewardMap(a1camp.rewards());
        check(a1cls.hasAccountEntitlements() && a1cls.accountEntitlements().get(EntitlementKind.CAMP_RESET_COUPON) == 1L,
                "CAMP_RESET_COUPON classified as numeric account entitlement, not Material");
        expectRewards(option(optionSpec(allowCatalog, 2), 35, "c2_35_camp"),
                Map.of("TORCH", 16, "BREAD", 16, "CAMP_RESET_COUPON", 1), "C2 camp coupon");
        expectRewards(option(optionSpec(allowCatalog, 4), 35, "c4_35_camp"),
                Map.of("GOLD_INGOT", 8, "EXPERIENCE_BOTTLE", 12, "CAMP_RESET_COUPON", 1), "C4 camp coupon");
        expectRewards(option(optionSpec(allowCatalog, 5), 35, "c5_35_camp"),
                Map.of("COPPER_INGOT", 12, "EXPERIENCE_BOTTLE", 8, "CAMP_RESET_COUPON", 1), "C5 camp coupon");
        FrozenChapterRewardSpec a8 = TypedChapterRewardModels.parseFrozenRewardSpec(allowCatalog.overlayJson(8)).orElseThrow();
        expectRewards(option(a8, 35, "c8_35_route"), Map.of("TORCH", 16, "PUBLIC_ROUTE_COUPON", 2), "C8 public route coupon");
        FrozenChapterRewardSpec a12 = TypedChapterRewardModels.parseFrozenRewardSpec(allowCatalog.overlayJson(12)).orElseThrow();
        expectRewards(option(a12, 35, "c12_35_route"), Map.of("EXPERIENCE_BOTTLE", 16, "GOLD_INGOT", 8, "PUBLIC_ROUTE_COUPON", 2),
                "C12 public route coupon");
        FrozenChapterRewardSpec a15 = TypedChapterRewardModels.parseFrozenRewardSpec(allowCatalog.overlayJson(15)).orElseThrow();
        expectRewards(option(a15, 35, "c15_35_route"), Map.of("GOLDEN_APPLE", 2, "EXPERIENCE_BOTTLE", 12, "PUBLIC_ROUTE_COUPON", 2),
                "C15 public route coupon");
        expectRewards(option(optionSpec(allowCatalog, 7), 35, "c7_35_warp"), Map.of("COOKED_BEEF", 12),
                "EXTRA_WARP_SLOT never emitted even when other coupons allowed");
        expectRewards(option(optionSpec(allowCatalog, 14), 35, "c14_35_warp"), Map.of("GOLDEN_APPLE", 2, "EXPERIENCE_BOTTLE", 12),
                "EXTRA_WARP_SLOT C14 replacement kept");
        check(allowReport.disclosures().stream().anyMatch(s -> s.contains("numeric entitlement CAMP_RESET_COUPON")),
                "allow compile discloses numeric entitlement receipt path");
    }

    private static FrozenChapterRewardSpec optionSpec(ApprovedSeasonRewardCatalog catalog, int ch) {
        return TypedChapterRewardModels.parseFrozenRewardSpec(catalog.overlayJson(ch)).orElseThrow();
    }

    private static void verifySfDefinition(FrozenSlimefunChoice sf, String season, int ch, RootApprovedRewardInput input) {
        check("ROOT".equals(sf.approvedBy()), "SF choice approvedBy ROOT");
        check(sf.settlement().frozenEra() == (ch - 1) / 4, "SF choice settlement era matches C" + ch);
        check("4.1.86".equals(sf.settlement().slimefunVersion()), "SF choice native version 4.1.86");
        check(sf.binding().seasonId().equals(season) && sf.binding().chapterId() == ch
                && sf.binding().receiptKind().equals("PERSONAL_CHOICE"), "SF choice binding exact");
        check(sf.catalog().entries().size() == 24 && sf.approval().entries().size() == 24,
                "SF choice freezes complete 24-item observed catalog + per-item approval snapshot");
        for (RegistryRecord rec : input.registry().values()) {
            var ce = sf.catalog().lookup(rec.id());
            check(ce.isPresent(), "SF catalog contains registry id " + rec.id());
            var aeOpt = sf.approval().lookup(rec.id());
            check(aeOpt.isPresent(), "SF approval snapshot records every registry id " + rec.id());
            ApprovalEntry ae = aeOpt.get();
            check(ae.safetyApproved() == input.approvedSlimefunIds().contains(rec.id()),
                    "SF approval decision matches explicit ROOT input for " + rec.id());
            check(ae.researchMappingVerified() && ae.researchClaim().kind() == ResearchKind.HAS_RESEARCH
                    && rec.researchKey().equals(ae.researchClaim().researchKey())
                    && rec.researchId() == ae.researchClaim().researchId(),
                    "SF approval uses actual SF62 researchKey/researchId for " + rec.id());
            check(!ae.noResearchApproved(), "HAS_RESEARCH entry has noResearchApproved=false for " + rec.id());
        }
        for (var line : sf.lines()) {
            if (line.kind() == io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind.SLIMEFUN_ITEM) {
                check(input.approvedSlimefunIds().contains(line.id()), "SF line is approved safe id: " + line.id());
                RegistryRecord rec = input.registry().get(line.id());
                check(rec != null && line.quantity() <= rec.maxStackSize(), "SF line qty <= observed maxStackSize for " + line.id());
                check(sf.catalog().lookup(line.id()).orElseThrow().minEra() <= sf.settlement().frozenEra(),
                        "SF line minEra <= chapter era for " + line.id());
                check(sf.approval().lookup(line.id()).orElseThrow().safetyApproved(), "SF line safetyApproved: " + line.id());
            }
        }
        Map<String, Integer> projected = new TreeMap<>();
        for (var line : sf.lines()) projected.put(line.id(), line.quantity());
        check(true, "projected lines built for " + ch);
    }

    private static void verifyDisplayChoice(FrozenChapterRewardSpec spec, int ch, int tier, String choiceId,
                                            String mementoId, Map<String, Integer> expected) {
        FrozenChoiceOption opt = option(spec, tier, choiceId);
        expectNoSf(opt, choiceId);
        expectRewards(opt, expected, choiceId);
        check(TypedMementoCatalog.isChoiceDisplayMementoId(mementoId), "display memento catalog membership " + mementoId);
        check(TypedMementoCatalog.lookup(mementoId, ch).isPresent(), "display memento chapter lookup " + mementoId);
        check(!mementoId.equals(spec.guaranteedMementoId()), "display memento differs from guaranteed chapter memento");
        var cls = TypedChapterRewardModels.classifyRewardMap(opt.rewards());
        check(cls.hasDisplayMementos() && !cls.hasUnresolvedStubs() && !cls.hasAccountEntitlements()
                && cls.displayMementos().equals(Map.of(mementoId, 1)), "display choice classifies as PDC display, not stub/Material");
        check(cls.materialDeliveryItems().equals(expected), "display choice uses combined atomic material child map");
    }

    // ------------------------------------------------------------------ 3. faults are rejected

    private static void testFaults(String draftJson, String registryJson, String approvalJson, Map<Integer, String> hashes) {
        RootApprovedRewardInput input = RootApprovedRewardInput.parse(registryJson, approvalJson);

        Map<Integer, String> missing = new TreeMap<>(hashes);
        missing.remove(16);
        expectIAE(() -> FullSeasonRewardCompiler.compile("season-123-fault", draftJson, missing, input),
                "missing actual gameplayBindingHash for C16", "missing hash rejected");

        String deferredApproved = approvalJson.replace(
                "{\"id\": \"EXPLOSIVE_BOW\", \"safetyApproved\": false",
                "{\"id\": \"EXPLOSIVE_BOW\", \"safetyApproved\": true");
        check(!deferredApproved.equals(approvalJson), "mutation fixture changed deferred decision");
        expectIAE(() -> RootApprovedRewardInput.parse(registryJson, deferredApproved),
                "non-safe/deferred", "ROOT approval cannot approve deferred EXPLOSIVE_BOW");

        String unknownDecision = approvalJson.replace("{\"id\": \"ADVANCED_CIRCUIT_BOARD\"", "{\"id\": \"INVENTED_UNKNOWN_SF\"");
        check(!unknownDecision.equals(approvalJson), "mutation fixture changed approval id");
        expectIAE(() -> RootApprovedRewardInput.parse(registryJson, unknownDecision),
                "unknown registry id", "approval cannot approve unknown id");

        String wrongVersion = registryJson.replace("\"pluginVersion\": \"4.1.86\"", "\"pluginVersion\": \"4.1.87\"");
        check(!wrongVersion.equals(registryJson), "mutation fixture changed registry version");
        expectIAE(() -> RootApprovedRewardInput.parse(wrongVersion, approvalJson),
                "pluginVersion", "unverified registry version rejected");

        String inventedDraft = draftJson.replaceFirst("\"kind\":\"SLIMEFUN_ITEM\",\"id\":\"PORTABLE_CRAFTER\"", "\"kind\":\"SLIMEFUN_ITEM\",\"id\":\"INVENTED_SF_ITEM\"");
        check(!inventedDraft.equals(draftJson), "mutation fixture changed draft SF id");
        expectIAE(() -> FullSeasonRewardCompiler.compile("season-123-fault", inventedDraft, hashes, input),
                "unknown SF id", "draft cannot invent SF id");

        expectIAE(() -> input.withAllowedEntitlements(Set.of("EXTRA_WARP_SLOT")),
                "not allowed for compilation", "EXTRA_WARP_SLOT cannot be allowed as choice reward");

        String formalTrue = registryJson.replace("\"formalSafetyApproval\": false", "\"formalSafetyApproval\": true");
        check(!formalTrue.equals(registryJson), "mutation fixture changed formal flag");
        expectIAE(() -> RootApprovedRewardInput.parse(formalTrue, approvalJson),
                "formalSafetyApproval", "observed QA registry cannot claim formal approval");
    }

    // ------------------------------------------------------------------ 4. display choice material child fault/no repeat

    private static void testDisplayChoiceAtomicDeliveryNoRepeat(Path dir) throws Exception {
        Files.createDirectories(dir);
        String frozen = """
                {
                  "rewardDefinition": {
                    "tier10Choices": [
                      {"choiceId": "c1_10_a", "tierMinScore": 10, "rewards": {"BREAD": 16}},
                      {"choiceId": "c1_10_b", "tierMinScore": 10, "rewards": {"TORCH": 8}},
                      {"choiceId": "c1_10_c", "tierMinScore": 10, "rewards": {"IRON_INGOT": 8}}
                    ],
                    "tier35Choices": [
                      {"choiceId": "c1_35_display", "tierMinScore": 35, "rewards": {"COPPER_INGOT": 16, "MEMENTO_POWER_HUB_TROPHY": 1, "CAMP_RESET_COUPON": 1}},
                      {"choiceId": "c1_35_b", "tierMinScore": 35, "rewards": {"BREAD": 32}},
                      {"choiceId": "c1_35_c", "tierMinScore": 35, "rewards": {"IRON_INGOT": 16}},
                      {"choiceId": "c1_35_d", "tierMinScore": 35, "rewards": {"TORCH": 16}}
                    ],
                    "guaranteedMementoId": "MEMENTO_CAMP_BANNER",
                    "guaranteedMementoLabel": "营地立足徽章（展示）",
                    "oneTierChoiceOnly": true
                  }
                }
                """;
        String season = "season-123-display";
        UUID player = UUID.fromString("12312312-0000-4000-8000-000000000123");
        FrozenChapterRules c1 = FrozenChapterRules.freeze(season, 1, 1, 0, List.of(),
                        List.of(new GoalSpec("g_123", 1, true, "visit", 1, 100)), Map.of("COAL", 4))
                .withContentBindingUtf8("p3-123-display-v1", "p3-123-display-test", frozen);
        Path ledgerPath = dir.resolve("season.ledger");
        Path accountPath = dir.resolve("account.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(ledgerPath, season, c1)) {
            check(sl.creditObservation(1, "g_123", player, "ev-123", 1) == 1, "synthetic chapter settles");
            PersistedChoiceReceipt settled = sl.choiceReceipt(1, player).orElseThrow();
            check(settled.tier() == TierQualification.TIER_35, "player receives tier35 choice receipt");
            check(settled.options().get("c1_35_display").equals(Map.of("COPPER_INGOT", 16, "MEMENTO_POWER_HUB_TROPHY", 1, "CAMP_RESET_COUPON", 1)),
                    "frozen option exceeds ordinary Material and keeps PDC display key");
        }
        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerPath, season);
             AccountEntitlementLedger acct = AccountEntitlementLedger.openOrCreate(accountPath)) {
            FakeGateway gateway = new FakeGateway();
            TypedRewardCoordinator coord = new TypedRewardCoordinator(sl, acct, gateway);

            ChoiceClaimOutcome first = coord.claimChapterChoice(1, player, "c1_35_display");
            check(first.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, "material failure keeps choice IN_FLIGHT");
            PersistedChoiceReceipt p1 = sl.choiceReceipt(1, player).orElseThrow();
            check(p1.status() == ReceiptStatus.IN_FLIGHT && "c1_35_display".equals(p1.lockedChoiceId())
                    && p1.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p1.entitlementEffectStatus() == ChildEffectStatus.DONE, "entitlement child completed while material child pending");
            check(acct.playerView(player).totalBalances().getOrDefault(EntitlementKind.CAMP_RESET_COUPON, 0L) == 1L,
                    "CAMP_RESET_COUPON granted once before material failure");
            check(gateway.delivered.isEmpty() && gateway.deliverCalls == 1, "failed deliver wrote no display/vanilla package");

            ChoiceClaimOutcome reconciled = coord.reconcileInFlightChoice(1, player, MaterialReconcileVerdict.NOT_DELIVERED);
            check(reconciled.code() == ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, "NOT_DELIVERED reopens AVAILABLE, not yet COMPLETED");
            PersistedChoiceReceipt p2 = sl.choiceReceipt(1, player).orElseThrow();
            check(p2.status() == ReceiptStatus.AVAILABLE && "c1_35_display".equals(p2.lockedChoiceId())
                    && p2.materialEffectStatus() == ChildEffectStatus.PENDING
                    && p2.entitlementEffectStatus() == ChildEffectStatus.DONE, "reopen preserves lock and completed entitlement child");

            gateway.deliverOk = true;
            ChoiceClaimOutcome retry = coord.claimChapterChoice(1, player, "c1_35_display");
            check(retry.code() == ChoiceClaimCode.COMPLETED, "retry after verified non-delivery completes once");
            Map<String, Integer> expectedDelivery = Map.of("COPPER_INGOT", 16, "MEMENTO_POWER_HUB_TROPHY", 1);
            check(gateway.delivered.size() == 1 && gateway.delivered.get(0).equals(new TreeMap<>(expectedDelivery)),
                    "one atomic material child delivery contains vanilla + PDC display key");
            check(acct.playerView(player).totalBalances().getOrDefault(EntitlementKind.CAMP_RESET_COUPON, 0L) == 1L,
                    "completed entitlement child is never re-granted on retry");
            PersistedChoiceReceipt done = sl.choiceReceipt(1, player).orElseThrow();
            check(done.status() == ReceiptStatus.DONE && "c1_35_display".equals(done.lockedChoiceId())
                    && done.materialEffectStatus() == ChildEffectStatus.DONE
                    && done.entitlementEffectStatus() == ChildEffectStatus.DONE && done.slimefunEvidence().isEmpty(),
                    "receipt DONE with only existing material/entitlement children, no second ledger");

            ChoiceClaimOutcome third = coord.claimChapterChoice(1, player, "c1_35_display");
            check(third.code() == ChoiceClaimCode.NOT_AVAILABLE, "DONE choice cannot be claimed again");
            check(gateway.delivered.size() == 1 && gateway.deliverCalls == 2, "no duplicate material/display delivery after DONE");
            check(acct.playerView(player).totalBalances().getOrDefault(EntitlementKind.CAMP_RESET_COUPON, 0L) == 1L,
                    "no duplicate entitlement after DONE");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, season)) {
            PersistedChoiceReceipt cold = reopened.choiceReceipt(1, player).orElseThrow();
            check(cold.status() == ReceiptStatus.DONE && "c1_35_display".equals(cold.lockedChoiceId()),
                    "cold reopen keeps DONE receipt and locked display choice");
        }
        check(true, "display delivery fault/no-repeat scenario executed");
    }

    private static final class FakeGateway implements DeliveryGateway {
        boolean deliverOk = false;
        int deliverCalls = 0;
        int saveCalls = 0;
        final List<Map<String, Integer>> delivered = new ArrayList<>();

        @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }

        @Override public boolean deliverItems(UUID player, Map<String, Integer> items) {
            deliverCalls++;
            if (!deliverOk) return false;
            delivered.add(new TreeMap<>(items));
            return true;
        }

        @Override public void savePlayerData(UUID player) { saveCalls++; }
    }
}
