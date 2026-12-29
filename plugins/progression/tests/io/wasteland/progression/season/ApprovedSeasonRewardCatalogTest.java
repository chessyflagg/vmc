package io.wasteland.progression.season;

import io.wasteland.progression.fullseason.FullSeasonRewardCompiler;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Representative pure test for the approved catalog bridge: pin, graft, old-chapter equality, wrong SHA. */
public final class ApprovedSeasonRewardCatalogTest {
    private static int checks;
    static void check(boolean c, String m) { checks++; if (!c) throw new AssertionError("FAIL " + m); }
    static void expectThrows(Runnable r, String m) {
        checks++;
        try { r.run(); } catch (RuntimeException expected) { return; }
        throw new AssertionError("FAIL expected rejection: " + m);
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of("").toAbsolutePath();
        Path pinnedFile = args.length > 0 ? Path.of(args[0]) : root.resolve("approved-rewards-DRAFT.json");
        Path draftFile = args.length > 1 ? Path.of(args[1]) : root.resolve("reward-draft-review.json");
        Path tmp = Files.createTempDirectory("p3-113-catalog-");
        String pinnedSha = "61589f479415b74ceed2ac43a6d9b4d7c5a721c554bc9ce6906ef5ed570b9924";

        // 1. pinned static catalog file and strict wrong-SHA rejection
        ApprovedSeasonRewardCatalog pinned = ApprovedSeasonRewardCatalog.loadPinned(pinnedFile, pinnedSha);
        check(pinned.chapters().size() == 16, "pinned catalog has 16 chapters");
        expectThrows(() -> ApprovedSeasonRewardCatalog.loadPinned(pinnedFile, "0".repeat(64)), "wrong catalog SHA rejected");
        expectThrows(() -> ApprovedSeasonRewardCatalog.parse(pinned.canonicalJson() + " ", "noncanonical"), "noncanonical rejected");

        // 2. Build actual synthetic 16-chapter gameplay bindings and compile a season catalog.
        String season = "p3-catalog-test";
        List<FrozenChapterRules> rules = new ArrayList<>();
        Map<Integer,String> hashes = new TreeMap<>();
        for (int ch = 1; ch <= 16; ch++) {
            FrozenChapterRules r = FrozenChapterRules.freeze(season, 1, ch, (ch - 1) / 4,
                    ch == 1 ? List.of() : List.of(ch - 1),
                    List.of(new GoalSpec("c" + ch + "_step", 1, true, "visit", 1, 100)),
                    new TreeMap<>(Map.of("IRON_INGOT", 1)))
                    .withContentBindingUtf8("synthetic-v1", "synthetic-json/v1", "{\"chapterId\":" + ch + "}");
            rules.add(r);
            hashes.put(ch, r.gameplayBindingHash());
        }
        FullSeasonRewardCompiler.CompileReport report = FullSeasonRewardCompiler.compile(
                season, Files.readString(draftFile, StandardCharsets.UTF_8), hashes);
        ApprovedSeasonRewardCatalog synthetic = ApprovedSeasonRewardCatalog.parse(report.canonicalCatalogJson(), "synthetic");
        check(synthetic.chapters().size() == 16, "compiled catalog has 16 chapters");
        check(report.disclosures().stream().anyMatch(x -> x.contains("typedCandidates")), "typed candidate fallback disclosed");
        check(report.disclosures().stream().anyMatch(x -> x.contains("sharedTypedLots")), "shared typed fallback disclosed");

        // 3. New C1 creation binds the exact overlay; cold open verifies every opened chapter.
        Path ledgerPath = tmp.resolve("catalog-season.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(ledgerPath, season, rules.get(0), synthetic)) {
            FrozenChapterRules c1 = sl.frozenRules(1).orElseThrow();
            check(c1.rewardOverlay() != null && c1.rewardOverlay().binding().contentHash()
                    .equals(synthetic.chapter(1).overlaySha256()), "C1 auto-bound exact overlay");
            check(c1.gameplayBindingHash().equals(rules.get(0).gameplayBindingHash()), "gameplay signature preserved");
            check(sl.creditObservation(1, "c1_step", QaSeasonFixtureBuilder.QA_P3_WARP1, "evt-c1", 1) == 1, "C1 completed");
            sl.openChapter(rules.get(1));
            FrozenChapterRules c2 = sl.frozenRules(2).orElseThrow();
            check(c2.rewardOverlay() != null && c2.rewardOverlay().binding().contentHash()
                    .equals(synthetic.chapter(2).overlaySha256()), "C2 openChapter grafted exact overlay");
            check(c2.gameplayBindingHash().equals(rules.get(1).gameplayBindingHash()), "C2 gameplay signature preserved");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, season,
                SeasonActorPolicy.qaOnly(), synthetic)) {
            check(reopened.trackedChapters().equals(List.of(1, 2)), "existing chapters reopen consistently");
        } catch (DurableCanonicalStore.StoreException ex) { throw new AssertionError(ex); }

        // 4. Existing old chapter without overlay must be rejected when a catalog is supplied; QA/legacy open stays compatible.
        Path legacyPath = tmp.resolve("legacy-no-overlay.ledger");
        try (SeasonLedger legacy = SeasonLedger.createNew(legacyPath, season, rules.get(0))) {
            check(legacy.frozenRules(1).orElseThrow().rewardOverlay() == null, "legacy C1 has no overlay");
        }
        expectThrows(() -> {
            try { SeasonLedger.openExisting(legacyPath, season, SeasonActorPolicy.qaOnly(), synthetic).close(); }
            catch (DurableCanonicalStore.StoreException ex) { throw new RuntimeException(ex); }
        }, "missing overlay on already-open chapter rejected");
        try (SeasonLedger compatible = SeasonLedger.openExisting(legacyPath, season)) {
            check(compatible.frozenRules(1).orElseThrow().rewardOverlay() == null, "QA/legacy open still compatible");
        } catch (DurableCanonicalStore.StoreException ex) { throw new AssertionError(ex); }

        // 5. Existing chapter overlay equality mismatch rejected.
        FullSeasonRewardCompiler.CompileReport different = FullSeasonRewardCompiler.compile(
                season, Files.readString(draftFile, StandardCharsets.UTF_8).replace("\"COAL\":12", "\"COAL\":13"), hashes);
        ApprovedSeasonRewardCatalog altered = ApprovedSeasonRewardCatalog.parse(different.canonicalCatalogJson(), "altered");
        expectThrows(() -> {
            try { SeasonLedger.openExisting(ledgerPath, season, SeasonActorPolicy.qaOnly(), altered).close(); }
            catch (DurableCanonicalStore.StoreException ex) { throw new RuntimeException(ex); }
        }, "different frozen overlay rejected");
        System.out.println("APPROVED_SEASON_REWARD_CATALOG_TEST_PASS checks=" + checks);
    }
}
