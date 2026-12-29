package io.wasteland.progression.season;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.wasteland.progression.fullseason.FullSeasonRewardCompiler;
import io.wasteland.progression.fullseason.RootApprovedRewardInput;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PackageResult;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PreparedPlan;
import io.wasteland.progression.season.TechBoxClaimCoordinator.ClaimCode;
import io.wasteland.progression.season.TechBoxClaimCoordinator.ClaimOutcome;
import io.wasteland.progression.season.TechBoxClaimCoordinator.Eligibility;
import io.wasteland.progression.season.TechBoxClaimCoordinator.Preparation;
import io.wasteland.progression.season.TechBoxRewardModels.BoxItem;
import io.wasteland.progression.season.TechBoxRewardModels.Category;
import io.wasteland.progression.season.TechBoxRewardModels.ClaimContext;
import io.wasteland.progression.season.TechBoxRewardModels.DeliveryContext;
import io.wasteland.progression.season.TechBoxRewardModels.FrozenTechBox;
import io.wasteland.progression.season.TechBoxRewardModels.Selection;
import io.wasteland.progression.season.TechBoxRewardModels.TechBoxResult;
import io.wasteland.progression.season.TypedChapterRewardModels.ChildEffectStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenChoiceOption;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedChoiceReceipt;
import io.wasteland.progression.season.TypedRewardCoordinator.MaterialReconcileVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Single focused P3-130 test: actual approved compiler techBox output for C6/C10/C14, frozen
 * digest/quantity binding, safe SF19 + enriched vanilla fallback, three-category weighting, pity
 * guarantee/preserve, durable single draw/no reroll across restart and explicit NOT_DELIVERED
 * replay, research-unavailable deterministic fallback, and reserve-before-write ledger reuse.
 *
 * <p>Pure Java only; no shell, network, Bukkit server or formal server data. Usage:
 * {@code TechBoxClaimCoordinatorTest [draft] [registry] [approval] [tmpDir]}.</p>
 */
public final class TechBoxClaimCoordinatorTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private interface ThrowingRunnable { void run() throws Exception; }

    private static void expectIAE(ThrowingRunnable action, String fragment, String msg) {
        try {
            action.run();
        } catch (IllegalArgumentException ex) {
            String text = String.valueOf(ex.getMessage());
            check(text.contains(fragment), msg + " expected fragment '" + fragment + "' got '" + text + "'");
            return;
        } catch (Throwable ex) {
            check(false, msg + " wrong exception type: " + ex);
            return;
        }
        check(false, msg + " expected IllegalArgumentException");
    }

    public static void main(String[] args) throws Exception {
        Path draftPath = Path.of(args.length > 0 ? args[0] : "reward-draft-review.json");
        Path registryPath = Path.of(args.length > 1 ? args[1] : "SF62-OBSERVED-REGISTRY.json");
        Path approvalPath = Path.of(args.length > 2 ? args[2] : "ROOT-REWARD-APPROVAL-123.json");
        Path tmp = Path.of(args.length > 3 ? args[3] : "build/test-tmp/p3-130");

        if (args.length > 4 && args[4].equals("p4-only")) { testP4Box(tmp, ApprovedSeasonRewardCatalog.load(draftPath)); return; }
        String draftJson = Files.readString(draftPath, StandardCharsets.UTF_8);
        String registryJson = Files.readString(registryPath, StandardCharsets.UTF_8);
        String approvalJson = Files.readString(approvalPath, StandardCharsets.UTF_8);
        Map<Integer, String> hashes = testHashes();

        RootApprovedRewardInput input = RootApprovedRewardInput.parse(registryJson, approvalJson);
        FullSeasonRewardCompiler.CompileReport report =
                FullSeasonRewardCompiler.compile("season-130-box", draftJson, hashes, input);
        ApprovedSeasonRewardCatalog catalog =
                ApprovedSeasonRewardCatalog.parse(report.canonicalCatalogJson(), "p3-130-catalog");

        testCompiledBoxSpecs(catalog, input);
        testWeightingPityAndParity(catalog);
        testClaimReservationReplayAndFallback(tmp.resolve("claim"), catalog);

        System.out.println("TECH_BOX_CLAIM_COORDINATOR_130_TESTS_OK assertions=" + checks);
    }

    private static void testP4Box(Path dir, ApprovedSeasonRewardCatalog catalog) throws Exception {
        Files.createDirectories(dir);
        String season="qa-p4-second-box";
        UUID u1 = new UUID(0,1), u2 = new UUID(0,2), u3 = new UUID(0,3);
        Path file=dir.resolve("season.ledger");
        try (SeasonLedger sl=SeasonLedger.createNew(file,season,rulesFor(season,1,catalog.overlayJson(1)))) {
            for(int ch=1;ch<=4;ch++)openAndSettle(sl,ch,catalog,u1);
            check(sl.activateP4WorldRewards(P4WorldRewardPolicy.load(),Set::of)==5,"P4 boundary");
            openAndSettle(sl,5,catalog,u1);
            JsonObject qaOverlay=JsonParser.parseString(catalog.overlayJson(6)).getAsJsonObject();
            for(JsonElement el:qaOverlay.getAsJsonObject("rewardDefinition").getAsJsonArray("tier35Choices")){
                var candidate=el.getAsJsonObject();
                if(candidate.has("techBox")){
                    var box=candidate.getAsJsonObject("techBox");
                    box.getAsJsonObject("binding").addProperty("seasonId",season);
                    box.addProperty("specSha256",TechBoxRewardModels.computeSpecDigest(box));
                }
            }
            sl.openChapter(FrozenChapterRules.freeze(season,1,6,1,List.of(),List.of(new GoalSpec("g_6",1,true,"visit",100,100)),Map.of("COAL",4)).withContentBindingUtf8("techbox130-test-v1","p3-techbox-test",qaOverlay.toString()));
            sl.creditObservation(6,"g_6",u1,"ev-u1",45);
            sl.creditObservation(6,"g_6",u2,"ev-u2",30);
            sl.creditObservation(6,"g_6",u3,"ev-u3",25);
            check(sl.isChapterCompleted(6),"C6 completed");
            var c=sl.p4WorldClaim(6,u3,"tier").orElseThrow();
            var opt=c.options().stream().filter(P4WorldRewardPolicy.Choice::box).findFirst().orElseThrow();
            check(opt.id().startsWith("tier20"),"20-tier techbox: "+opt.id());
            check(sl.beginP4WorldClaim(6,u3,"tier",opt.id()),"lazy box reservation");
            var r=sl.choiceReceipt(6,u3).orElseThrow();
            check(r.options().keySet().equals(Set.of("c6_35_box")),"only frozen legacy box");
            FakeGateway gw=new FakeGateway(sl);
            gw.eligible=allItems(option(qaOverlay.toString(),35,"c6_35_box").techBox());
            FakeRolls rolls=new FakeRolls(); rolls.value=0;
            var coord=new TechBoxClaimCoordinator(sl);
            var result=coord.claimTechBox(6,u3,"c6_35_box",gw,rolls);
            check(result.code()==ClaimCode.COMPLETED,"native box delivery "+result);
            check(sl.finishP4WorldClaim(6,u3,"tier",true),"P4 finish");
            check(!sl.beginP4WorldClaim(6,u3,"tier",opt.id()),"P4 repeat blocked");
            check(coord.claimTechBox(6,u3,"c6_35_box",gw,rolls).code()==ClaimCode.NOT_AVAILABLE,"legacy repeat blocked");
        }
        System.out.println("P4_DYNAMIC_20_NATIVE_BOX_PASS assertions="+checks);
    }
    private static Map<Integer, String> testHashes() {
        Map<Integer, String> hashes = new TreeMap<>();
        for (int i = 1; i <= 16; i++) hashes.put(i, String.format("%064d", i));
        return hashes;
    }

    private static FrozenChoiceOption option(String overlayJson, int tier, String choiceId) {
        var spec = TypedChapterRewardModels.parseFrozenRewardSpec(overlayJson).orElseThrow();
        for (FrozenChoiceOption o : spec.optionsForTier(tier == 10
                ? TypedChapterRewardModels.TierQualification.TIER_10
                : TypedChapterRewardModels.TierQualification.TIER_35)) {
            if (o.choiceId().equals(choiceId)) return o;
        }
        throw new AssertionError("missing choice " + choiceId);
    }

    private static Map<String, Integer> itemMap(FrozenTechBox box, Category category) {
        TreeMap<String, Integer> out = new TreeMap<>();
        for (BoxItem item : box.items(category)) out.put(item.id(), item.qty());
        return out;
    }

    private static JsonObject rawTechBox(String overlayJson, String choiceId) {
        JsonObject root = JsonParser.parseString(overlayJson).getAsJsonObject();
        JsonArray t35 = root.getAsJsonObject("rewardDefinition").getAsJsonArray("tier35Choices");
        for (JsonElement el : t35) {
            JsonObject obj = el.getAsJsonObject();
            if (choiceId.equals(obj.get("choiceId").getAsString())) {
                return obj.getAsJsonObject("techBox");
            }
        }
        throw new AssertionError("missing raw techBox for " + choiceId);
    }

    // ------------------------------------------------------------------ 1. actual compiler output

    private static void testCompiledBoxSpecs(ApprovedSeasonRewardCatalog catalog, RootApprovedRewardInput input) {
        String[][] boxes = {
                {"6", "c6_35_box", "TECH_BOX_ERA2"},
                {"10", "c10_35_box", "TECH_BOX_ERA3"},
                {"14", "c14_35_box", "TECH_BOX_ERA4"}
        };
        for (String[] b : boxes) {
            int ch = Integer.parseInt(b[0]);
            String choiceId = b[1];
            String boxId = b[2];
            String overlay = catalog.overlayJson(ch);
            FrozenChoiceOption opt = option(overlay, 35, choiceId);
            check(opt.slimefunChoice() == null && opt.techBox() != null,
                    "C" + ch + " box is a frozen techBox (not legacy/SF stub)");
            for (String key : opt.rewards().keySet()) {
                check(!key.startsWith("TECH_BOX_"), "C" + ch + " never emits TECH_BOX stub key: " + key);
            }
            FrozenTechBox box = opt.techBox();
            check(box.binding().boxId().equals(boxId)
                    && box.binding().choiceId().equals(choiceId)
                    && box.binding().chapterId() == ch
                    && box.binding().receiptKind().equals(TechBoxRewardModels.RECEIPT_KIND),
                    "C" + ch + " box binding exact");
            check(box.settlement().frozenEra() == (ch - 1) / 4
                    && box.approvedBy().equals("ROOT")
                    && box.settlement().slimefunVersion().equals("4.1.86"),
                    "C" + ch + " box ROOT/era/version binding");
            check(box.catalog().entries().size() == 24 && box.approval().entries().size() == 24,
                    "C" + ch + " box freezes complete 24 SF62 catalog + approval snapshot");
            JsonObject rawBox = rawTechBox(overlay, choiceId);
            check(box.specSha256().matches("[0-9a-f]{64}")
                    && box.specSha256().equals(TechBoxRewardModels.computeSpecDigest(rawBox)),
                    "C" + ch + " box canonical specSha256 verified");
            for (Category cat : Category.values()) {
                for (BoxItem item : box.items(cat)) {
                    if (item.kind() == LineKind.SLIMEFUN_ITEM) {
                        check(input.approvedSlimefunIds().contains(item.id()),
                                "C" + ch + " box SF candidate is in explicit ROOT safe19: " + item.id());
                        check(!RootApprovedRewardInput.DEFERRED_SLIMEFUN_IDS.contains(item.id()),
                                "C" + ch + " box never contains deferred/unsafe SF: " + item.id());
                        check(box.catalog().lookup(item.id()).orElseThrow().minEra() <= box.settlement().frozenEra(),
                                "C" + ch + " box candidate era gated: " + item.id());
                    }
                }
            }
            check(box.fallbackVanilla().keySet().stream().anyMatch(id -> id.endsWith("_PICKAXE")
                            || id.endsWith("_SWORD") || id.endsWith("_CHESTPLATE") || id.endsWith("_AXE")),
                    "C" + ch + " box fallback includes safe vanilla equipment");
            check(box.fallbackVanilla().containsKey("DIAMOND")
                            || box.fallbackVanilla().containsKey("AMETHYST_SHARD"),
                    "C" + ch + " box fallback includes rare vanilla materials");
        }

        String c6 = catalog.overlayJson(6);
        FrozenTechBox box6 = option(c6, 35, "c6_35_box").techBox();
        check(itemMap(box6, Category.COMPONENT).equals(Map.of(
                        "BASIC_CIRCUIT_BOARD", 4, "BATTERY", 3, "STEEL_INGOT", 6)),
                "C6 box component actual draft quantities");
        check(itemMap(box6, Category.TOOL_OR_EQUIPMENT).equals(Map.of("PORTABLE_CRAFTER", 1)),
                "C6 box safe tool candidate actual quantity");
        check(itemMap(box6, Category.MACHINE_OR_RARE).equals(Map.of(
                        "SMALL_CAPACITOR", 1, "ELECTRIC_FURNACE", 1)),
                "C6 box safe machine candidates actual quantities");
        check(box6.fallbackVanilla().equals(Map.ofEntries(
                        Map.entry("IRON_INGOT", 20), Map.entry("GOLD_INGOT", 8),
                        Map.entry("EXPERIENCE_BOTTLE", 12), Map.entry("DIAMOND", 2),
                        Map.entry("IRON_PICKAXE", 1), Map.entry("IRON_SWORD", 1),
                        Map.entry("IRON_CHESTPLATE", 1))),
                "C6 box enriched meaningful fallback");
        check(option(c6, 35, "c6_35_box").rewards().equals(Map.of(
                        "IRON_INGOT", 20, "GOLD_INGOT", 8, "EXPERIENCE_BOTTLE", 12)),
                "C6 box legacy option rewards map kept for 123 compatibility");

        String c10 = catalog.overlayJson(10);
        FrozenTechBox box10 = option(c10, 35, "c10_35_box").techBox();
        check(itemMap(box10, Category.COMPONENT).equals(Map.of(
                        "ADVANCED_CIRCUIT_BOARD", 2, "STEEL_INGOT", 8)),
                "C10 box safe components only");
        check(itemMap(box10, Category.TOOL_OR_EQUIPMENT).isEmpty(),
                "C10 box excludes deferred STEEL_MULTI_TOOL/ICY_BOW (empty tool category)");
        check(itemMap(box10, Category.MACHINE_OR_RARE).equals(Map.of(
                        "MEDIUM_CAPACITOR", 1, "ELECTRIC_INGOT_FACTORY", 1)),
                "C10 box safe machines only");
        check(box10.fallbackVanilla().containsKey("DIAMOND") && box10.fallbackVanilla().containsKey("DIAMOND_PICKAXE"),
                "C10 box fallback rare material + safe equipment");

        String c14 = catalog.overlayJson(14);
        FrozenTechBox box14 = option(c14, 35, "c14_35_box").techBox();
        check(itemMap(box14, Category.COMPONENT).equals(Map.of(
                        "REINFORCED_ALLOY_INGOT", 3, "REINFORCED_PLATE", 3, "COOLING_UNIT", 2)),
                "C14 box safe components actual quantities");
        check(itemMap(box14, Category.TOOL_OR_EQUIPMENT).isEmpty(),
                "C14 box excludes deferred REINFORCED_ALLOY_MULTI_TOOL");
        check(itemMap(box14, Category.MACHINE_OR_RARE).equals(Map.of("LARGE_CAPACITOR", 1)),
                "C14 box safe machine actual quantity");
        check(box14.fallbackVanilla().containsKey("AMETHYST_SHARD")
                        && box14.fallbackVanilla().containsKey("DIAMOND_CHESTPLATE"),
                "C14 box fallback rare material + safe equipment");

        // freeze binding: mutating quantities or a candidate without recomputing digest must fail
        JsonObject boxObj = rawTechBox(c6, "c6_35_box");
        check(boxObj != null, "C6 raw techBox JSON present");
        JsonObject tamperedQty = JsonParser.parseString(boxObj.toString()).getAsJsonObject();
        tamperedQty.getAsJsonObject("categories").getAsJsonArray("component")
                .get(0).getAsJsonObject().addProperty("qty", 2);
        JsonObject finalBoxObj = boxObj;
        expectIAE(() -> TechBoxRewardModels.parseTechBox(tamperedQty, "c6_35_box"),
                "specSha256 mismatch", "box quantity tamper rejected by digest");
        JsonObject tamperedId = JsonParser.parseString(finalBoxObj.toString()).getAsJsonObject();
        tamperedId.getAsJsonObject("categories").getAsJsonArray("component")
                .get(0).getAsJsonObject().addProperty("id", "COPPER_WIRE");
        expectIAE(() -> TechBoxRewardModels.parseTechBox(tamperedId, "c6_35_box"),
                "specSha256 mismatch", "box candidate tamper rejected by digest");
    }

    // ------------------------------------------------------------------ 2. weighting/pity pure logic

    private static List<BoxItem> allItems(FrozenTechBox box) {
        List<BoxItem> out = new ArrayList<>();
        for (Category cat : Category.values()) out.addAll(box.items(cat));
        return TechBoxRewardModels.sortPool(out);
    }

    private static void testWeightingPityAndParity(ApprovedSeasonRewardCatalog catalog) {
        FrozenTechBox box = option(catalog.overlayJson(6), 35, "c6_35_box").techBox();
        List<BoxItem> all = allItems(box);
        List<BoxItem> compOnly = all.stream().filter(i -> i.category() == Category.COMPONENT).toList();
        List<BoxItem> advOnly = all.stream().filter(i -> i.category().advanced()).toList();
        check(TechBoxRewardModels.selectionBound(all, 0) == 100,
                "three non-empty categories use 60+30+10=100");
        check(TechBoxRewardModels.selectionBound(advOnly, 0) == 40,
                "empty category weights normalize over remaining non-empty pools");
        check(TechBoxRewardModels.selectionBound(compOnly, 1) == 60,
                "component-only pool uses original component weight below threshold");
        check(TechBoxRewardModels.selectionBound(compOnly, 2) == 0,
                "pity with no eligible advanced pool needs no roll and preserves pity");
        Selection c0 = TechBoxRewardModels.select(box, all, 0, 59);
        check(!c0.fallback() && c0.category() == Category.COMPONENT && c0.pityAfter() == 1
                        && !c0.guaranteed() && c0.lines().equals(List.of(new TechBoxRewardModels.BoxLine(
                        LineKind.SLIMEFUN_ITEM, compOnly.get(compOnly.size() - 1).id(),
                        compOnly.get(compOnly.size() - 1).qty()))),
                "roll 59 stays in component weight and selects last equal candidate");
        Selection t0 = TechBoxRewardModels.select(box, all, 0, 60);
        check(!t0.fallback() && t0.category() == Category.TOOL_OR_EQUIPMENT && t0.pityAfter() == 0,
                "roll 60 enters toolOrEquipment (advanced resets pity)");
        Selection m0 = TechBoxRewardModels.select(box, all, 0, 90);
        check(!m0.fallback() && m0.category() == Category.MACHINE_OR_RARE && m0.pityAfter() == 0,
                "roll 90 enters machineOrRare (advanced resets pity)");
        Selection p1 = TechBoxRewardModels.select(box, compOnly, 0, 0);
        Selection p2 = TechBoxRewardModels.select(box, compOnly, 1, 0);

        check(p1.pityAfter() == 1 && p2.pityAfter() == 2,
                "two consecutive component-only opens increment pity 1->2");
        Selection guaranteed = TechBoxRewardModels.select(box, all, 2, 0);
        check(!guaranteed.fallback() && guaranteed.guaranteed()
                        && guaranteed.category() != null && guaranteed.category().advanced()
                        && guaranteed.pityAfter() == 0,
                "third open after 2 components guarantees advanced when advanced pool exists");
        Selection preserved = TechBoxRewardModels.select(box, compOnly, 2, 0);
        check(preserved.fallback() && preserved.category() == null && !preserved.guaranteed()
                        && preserved.pityAfter() == 2
                        && preserved.lines().equals(box.fallbackLines()),
                "pity preserves count and uses deterministic valuable vanilla fallback when no advanced pool");
        expectIAE(() -> TechBoxRewardModels.select(box, all, 0, 100),
                "out of range", "roll outside weighted bound rejected");
    }

    // ------------------------------------------------------------------ 3. coordinator/ledger flow

    private static FrozenChapterRules rulesFor(String season, int ch, String overlayJson) {
        int era = (ch - 1) / 4;
        return FrozenChapterRules.freeze(season, 1, ch, era, List.of(),
                        List.of(new GoalSpec("g_" + ch, 1, true, "visit", 1, 100)), Map.of("COAL", 4))
                .withContentBindingUtf8("techbox130-test-v1", "p3-techbox-test", overlayJson);
    }

    private static void openAndSettle(SeasonLedger sl, int ch, ApprovedSeasonRewardCatalog catalog, UUID player) {
        if (ch > 1 && (ch - 1) % 4 == 0) {
            int fromEra = (ch - 1) / 4 - 1;
            check(sl.requestEraAdvance(player), "era advance request C" + ch);
            check(sl.beginApplyEraAdvance(), "era advance apply C" + ch);
            check(sl.confirmEraAdvance(fromEra, true), "era advance confirm C" + ch);
        }
        if (ch > 1) sl.openChapter(rulesFor(sl.activeSeasonId(), ch, catalog.overlayJson(ch)));
        check(sl.creditObservation(ch, "g_" + ch, player, "ev-box-" + ch, 1) == 1,
                "synthetic C" + ch + " settles for box test");
        check(sl.isChapterCompleted(ch), "C" + ch + " completed after settlement");
    }

    private static void testClaimReservationReplayAndFallback(Path dir, ApprovedSeasonRewardCatalog catalog)
            throws Exception {
        Files.createDirectories(dir);
        String season = "season-130-box";
        UUID player = UUID.fromString("13013013-0000-4000-8000-000000000130");
        Path ledgerFile = dir.resolve("season.ledger");
        FrozenTechBox box6 = option(catalog.overlayJson(6), 35, "c6_35_box").techBox();
        FrozenTechBox box10 = option(catalog.overlayJson(10), 35, "c10_35_box").techBox();
        TechBoxResult savedResult = null;

        try (SeasonLedger sl = SeasonLedger.createNew(ledgerFile, season, rulesFor(season, 1, catalog.overlayJson(1)))) {
            openAndSettle(sl, 1, catalog, player);
            for (int ch = 2; ch <= 6; ch++) openAndSettle(sl, ch, catalog, player);

            PersistedChoiceReceipt rec = sl.choiceReceipt(6, player).orElseThrow();
            check(rec.status() == ReceiptStatus.AVAILABLE && rec.tier() == TypedChapterRewardModels.TierQualification.TIER_35
                    && rec.options().containsKey("c6_35_box"), "C6 tier35 box option receipt available");
            check(sl.isFrozenTechBoxOption(6, rec.tier(), "c6_35_box"), "ledger classifies frozen box option");
            check(!sl.isFrozenSlimefunChoiceOption(6, rec.tier(), "c6_35_box"), "box option not taken over by SF direct path");

            TechBoxClaimCoordinator coord = new TechBoxClaimCoordinator(sl);
            var preview = coord.previewBox(6, player, "c6_35_box").orElseThrow();
            check(preview.boxId().equals("TECH_BOX_ERA2") && preview.currentPity() == 0
                    && preview.pityThreshold() == 2 && preview.lockedResult().isEmpty(),
                    "box preview exposes selected box id + pity policy, no result yet");

            FakeGateway gw = new FakeGateway(sl);
            gw.eligible = allItems(box6);
            gw.commitMode = CommitMode.UNCERTAIN;
            gw.onCommit = () -> check(sl.choiceReceipt(6, player).orElseThrow().status() == ReceiptStatus.IN_FLIGHT
                            && sl.techBoxResult(6, player).isPresent()
                            && sl.techBoxPity(player) == 1,
                    "durable receipt/result/pity reserved BEFORE item write attempt");
            FakeRolls rolls = new FakeRolls();
            rolls.value = 0;
            ClaimOutcome first = coord.claimTechBox(6, player, "c6_35_box", gw, rolls);
            check(first.code() == ClaimCode.UNCERTAIN_IN_FLIGHT && first.result() != null,
                    "uncertain commit keeps IN_FLIGHT with persisted result: " + first.code() + "/" + first.detail());
            check(gw.probeCalls == 1 && gw.prepareCalls == 1 && gw.commitCalls == 1 && gw.writes == 0,
                    "single probe/prepare/commit attempt; uncertain commit did not claim write");
            check(rolls.calls == 1 && rolls.lastBound == 100 && first.result().roll() == 0
                            && !first.result().fallback() && first.result().category() == Category.COMPONENT
                            && first.result().pityBefore() == 0 && first.result().pityAfter() == 1
                            && first.result().lines().equals(List.of(new TechBoxRewardModels.BoxLine(
                                    LineKind.SLIMEFUN_ITEM, "BASIC_CIRCUIT_BOARD", 4))),
                    "server roll drawn once in [0,100), component outcome, pity 0->1, exact rolled line");
            savedResult = first.result();
            PersistedChoiceReceipt inFlight = sl.choiceReceipt(6, player).orElseThrow();
            check(inFlight.status() == ReceiptStatus.IN_FLIGHT && "c6_35_box".equals(inFlight.lockedChoiceId())
                            && inFlight.materialEffectStatus() == ChildEffectStatus.PENDING
                            && inFlight.entitlementEffectStatus() == ChildEffectStatus.NONE
                            && sl.techBoxResult(6, player).orElseThrow().equals(savedResult)
                            && sl.techBoxPity(player) == 1,
                    "C6 receipt IN_FLIGHT/locked/PENDING/result/pity durable");
        }

        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerFile, season)) {
            check(sl.techBoxResult(6, player).orElseThrow().equals(savedResult) && sl.techBoxPity(player) == 1,
                    "cold restart keeps exact persisted result and pity (no redraw)");
            TechBoxClaimCoordinator coord = new TechBoxClaimCoordinator(sl);
            ClaimOutcome unknown = coord.reconcileInFlight(6, player, MaterialReconcileVerdict.UNKNOWN);
            check(unknown.code() == ClaimCode.UNKNOWN_KEPT_IN_FLIGHT
                            && sl.choiceReceipt(6, player).orElseThrow().status() == ReceiptStatus.IN_FLIGHT,
                    "explicit UNKNOWN keeps IN_FLIGHT without mutation");
            ClaimOutcome reopened = coord.reconcileInFlight(6, player, MaterialReconcileVerdict.NOT_DELIVERED);
            check(reopened.code() == ClaimCode.RECONCILED_AVAILABLE
                            && reopened.result().equals(savedResult),
                    "explicit NOT_DELIVERED reopens AVAILABLE preserving exact locked result");
            PersistedChoiceReceipt avail = sl.choiceReceipt(6, player).orElseThrow();
            check(avail.status() == ReceiptStatus.AVAILABLE && "c6_35_box".equals(avail.lockedChoiceId())
                            && avail.materialEffectStatus() == ChildEffectStatus.PENDING
                            && sl.techBoxPity(player) == 1,
                    "NOT_DELIVERED preserves lock/result/pity for exact replay");

            FakeGateway retryGw = new FakeGateway(sl);
            retryGw.eligible = List.of(); // even if live pool changes, locked replay must reuse result
            retryGw.commitMode = CommitMode.SAVED;
            FakeRolls forbid = new FakeRolls();
            forbid.forbid = true;
            ClaimOutcome retry = coord.claimTechBox(6, player, "c6_35_box", retryGw, forbid);
            check(retry.code() == ClaimCode.COMPLETED && retry.result().equals(savedResult),
                    "NOT_DELIVERED retry completes with exact original result");
            check(retryGw.probeCalls == 0 && forbid.calls == 0 && retryGw.prepareCalls == 1
                            && retryGw.commitCalls == 1 && retryGw.writes == 1,
                    "retry skips eligibility/roll entirely, one prepare/commit/write only");
            PersistedChoiceReceipt done = sl.choiceReceipt(6, player).orElseThrow();
            check(done.status() == ReceiptStatus.DONE && done.materialEffectStatus() == ChildEffectStatus.DONE
                            && done.entitlementEffectStatus() == ChildEffectStatus.NONE
                            && "c6_35_box".equals(done.lockedChoiceId())
                            && sl.techBoxResult(6, player).orElseThrow().equals(savedResult)
                            && sl.techBoxPity(player) == 1,
                    "C6 box DONE with existing receipt only, result/pity unchanged");
            ClaimOutcome repeat = coord.claimTechBox(6, player, "c6_35_box", retryGw, forbid);
            check(repeat.code() == ClaimCode.NOT_AVAILABLE && retryGw.prepareCalls == 1
                            && retryGw.commitCalls == 1 && retryGw.writes == 1,
                    "DONE box cannot be reopened/replayed");
        }

        try (SeasonLedger sl = SeasonLedger.openExisting(ledgerFile, season)) {
            check(sl.choiceReceipt(6, player).orElseThrow().status() == ReceiptStatus.DONE
                            && sl.techBoxResult(6, player).orElseThrow().equals(savedResult),
                    "cold reopen keeps C6 box DONE and exact result");

            for (int ch = 7; ch <= 10; ch++) openAndSettle(sl, ch, catalog, player);
            TechBoxClaimCoordinator coord = new TechBoxClaimCoordinator(sl);
            var preview10 = coord.previewBox(10, player, "c10_35_box").orElseThrow();
            check(preview10.boxId().equals("TECH_BOX_ERA3") && preview10.currentPity() == 1,
                    "C10 preview shows selected era3 box and persisted pity progress");

            FakeGateway noResearchGw = new FakeGateway(sl);
            noResearchGw.eligible = List.of(); // no eligible SF = research unavailable / disabled; never lock-fail
            noResearchGw.commitMode = CommitMode.SAVED;
            FakeRolls noRoll = new FakeRolls();
            noRoll.forbid = true;
            ClaimOutcome fallback = coord.claimTechBox(10, player, "c10_35_box", noResearchGw, noRoll);
            check(fallback.code() == ClaimCode.COMPLETED && fallback.result() != null,
                    "research-unavailable claim succeeds via deterministic vanilla fallback without locking failure");
            TechBoxResult fr = fallback.result();
            check(fr.fallback() && fr.category() == null && fr.roll() == 0 && !fr.guaranteed()
                            && fr.pityBefore() == 1 && fr.pityAfter() == 1
                            && fr.lines().stream().allMatch(l -> l.kind() == LineKind.VANILLA_MATERIAL)
                            && fr.lineMap().equals(box10.fallbackVanilla())
                            && noRoll.calls == 0 && noResearchGw.writes == 1,
                    "fallback is exact enriched valuable vanilla kit, no roll/research unlock, pity preserved");
            check(fr.lineMap().containsKey("DIAMOND") && fr.lineMap().containsKey("DIAMOND_PICKAXE"),
                    "fallback carries rare material + safe vanilla equipment");
            check(sl.choiceReceipt(10, player).orElseThrow().status() == ReceiptStatus.DONE
                            && sl.techBoxResult(10, player).orElseThrow().equals(fr)
                            && sl.techBoxPity(player) == 1,
                    "C10 fallback receipt DONE with exact result and preserved pity");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerFile, season)) {
            check(reopened.techBoxResult(6, player).orElseThrow().equals(savedResult)
                    && reopened.techBoxPity(player) == 1,
                    "final cold restart preserves both box receipts and pity without reroll");
        }
    }

    private enum CommitMode { SAVED, NOT_WRITTEN, UNCERTAIN }

    private static final class FakeRolls implements TechBoxClaimCoordinator.RollSource {
        long value;
        boolean forbid;
        int calls;
        long lastBound;

        @Override
        public long nextRoll(long bound) {
            calls++;
            lastBound = bound;
            if (forbid) throw new AssertionError("roll must not be drawn on locked replay/fallback");
            if (value < 0 || value >= bound) throw new IllegalArgumentException("bad fake roll");
            return value;
        }
    }

    private static final class FakePlan implements PreparedPlan {
        final String code;
        boolean used;
        FakePlan(String code) { this.code = code; }
    }

    private static final class FakeGateway implements TechBoxClaimCoordinator.BoxGateway {
        final SeasonLedger ledger;
        List<BoxItem> eligible = List.of();
        CommitMode commitMode = CommitMode.SAVED;
        Runnable onCommit;
        int probeCalls;
        int prepareCalls;
        int commitCalls;
        int writes;

        FakeGateway(SeasonLedger ledger) { this.ledger = ledger; }

        @Override
        public Eligibility probeEligibility(ClaimContext context) {
            probeCalls++;
            return Eligibility.of(eligible);
        }

        @Override
        public Preparation prepare(DeliveryContext context) {
            prepareCalls++;
            return new Preparation(true, new FakePlan(context.code()), context, "fake prepared");
        }

        @Override
        public PackageResult commitOnce(PreparedPlan plan, DeliveryContext reserved) {
            commitCalls++;
            if (onCommit != null) onCommit.run();
            if (!(plan instanceof FakePlan fp) || fp.used || !fp.code.equals(reserved.code())) {
                return PackageResult.UNCERTAIN;
            }
            fp.used = true;
            return switch (commitMode) {
                case SAVED -> { writes++; yield PackageResult.SAVED; }
                case NOT_WRITTEN -> PackageResult.NOT_WRITTEN;
                case UNCERTAIN -> PackageResult.UNCERTAIN;
            };
        }
    }
}
