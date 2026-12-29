package io.wasteland.progression.season;

import io.wasteland.progression.fullseason.FullSeasonJson;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Immutable, pinned full-season reward catalog.  It is deliberately separate from the
 * gameplay content binding: changing a reward overlay never changes a gameplay signature.
 * The catalog is fail-closed and is never enabled by itself; the production composition root
 * must opt in explicitly.
 */
public final class ApprovedSeasonRewardCatalog {
    public static final String SCHEMA = "p3-approved-season-reward-catalog-v1";
    /** SHA-256 pin of the checked-in draft catalog; ROOT must replace it after final gameplay-hash compilation. */
    public static final String CANDIDATE_DRAFT_CATALOG_SHA256 =
            "90cc3a69bfea8be8b3f31670465b400bb576deb60a3b8da66760313d7335e81a";
    public static final int CHAPTER_COUNT = 16;
    private static final String HEX64 = "[0-9a-f]{64}";

    public record ChapterOverlay(int chapterId, String gameplayBindingHash, String overlaySha256,
                                 String canonicalOverlayJson) {
        public ChapterOverlay {
            if (chapterId < 1 || chapterId > CHAPTER_COUNT) throw new IllegalArgumentException("chapterId");
            requireHash(gameplayBindingHash, "gameplayBindingHash");
            requireHash(overlaySha256, "overlaySha256");
            if (canonicalOverlayJson == null || canonicalOverlayJson.isBlank()) throw new IllegalArgumentException("overlay");
            Map<String,Object> parsed = FullSeasonJson.parseObject(canonicalOverlayJson, "catalog overlay C" + chapterId);
            if (!FullSeasonJson.canonicalize(parsed).equals(canonicalOverlayJson)) throw new IllegalArgumentException("noncanonical overlay");
            if (!overlaySha256.equals(FullSeasonJson.sha256Hex(canonicalOverlayJson))) throw new IllegalArgumentException("overlay sha mismatch");
            int actual = FullSeasonJson.reqInt(parsed, "chapterId", "overlay");
            if (actual != chapterId) throw new IllegalArgumentException("overlay chapter mismatch");
            String actualGameplay = FullSeasonJson.reqString(parsed, "gameplayBindingHash", "overlay");
            if (!actualGameplay.equals(gameplayBindingHash)) throw new IllegalArgumentException("overlay gameplay hash mismatch");
        }
    }

    private final String seasonId;
    private final String catalogSha256;
    private final String canonicalJson;
    private final Map<Integer, ChapterOverlay> chapters;

    private ApprovedSeasonRewardCatalog(String seasonId, String catalogSha256, String canonicalJson,
                                        Map<Integer, ChapterOverlay> chapters) {
        this.seasonId = seasonId;
        this.catalogSha256 = catalogSha256;
        this.canonicalJson = canonicalJson;
        this.chapters = Collections.unmodifiableMap(new TreeMap<>(chapters));
    }

    public static ApprovedSeasonRewardCatalog load(Path path) {
        Objects.requireNonNull(path, "path");
        try { return parse(Files.readString(path, StandardCharsets.UTF_8), path.toString()); }
        catch (java.io.IOException ex) { throw new IllegalArgumentException("cannot read approved reward catalog: " + path, ex); }
    }

    public static ApprovedSeasonRewardCatalog parse(String json, String label) {
        Map<String,Object> root = FullSeasonJson.parseObject(json, label);
        if (!root.keySet().equals(Set.of("schema", "seasonId", "chapters"))) throw new IllegalArgumentException("catalog keys");
        if (!SCHEMA.equals(FullSeasonJson.reqString(root, "schema", label))) throw new IllegalArgumentException("catalog schema");
        String seasonId = FullSeasonJson.reqString(root, "seasonId", label);
        List<Object> arr = FullSeasonJson.reqArray(root, "chapters", label);
        if (arr.size() != CHAPTER_COUNT) throw new IllegalArgumentException("catalog requires exactly 16 chapters");
        Map<Integer, ChapterOverlay> out = new TreeMap<>();
        for (Object raw : arr) {
            Map<String,Object> row = FullSeasonJson.asObject(raw, label + ".chapters");
            if (!row.keySet().equals(Set.of("chapterId", "gameplayBindingHash", "overlaySha256", "overlay")))
                throw new IllegalArgumentException("catalog chapter keys");
            int ch = FullSeasonJson.reqInt(row, "chapterId", label);
            String gameplay = FullSeasonJson.reqString(row, "gameplayBindingHash", label);
            String overlay = FullSeasonJson.reqString(row, "overlay", label);
            String sha = FullSeasonJson.reqString(row, "overlaySha256", label);
            if (out.put(ch, new ChapterOverlay(ch, gameplay, sha, overlay)) != null) throw new IllegalArgumentException("duplicate chapter");
        }
        for (int ch = 1; ch <= CHAPTER_COUNT; ch++) if (!out.containsKey(ch)) throw new IllegalArgumentException("missing chapter " + ch);
        String canonical = FullSeasonJson.canonicalize(root);
        if (!canonical.equals(json)) throw new IllegalArgumentException("noncanonical approved reward catalog");
        return new ApprovedSeasonRewardCatalog(seasonId, FullSeasonJson.sha256Hex(canonical), canonical, out);
    }

    /** Loads the checked-in draft catalog using its compile-time SHA-256 pin. */
    public static ApprovedSeasonRewardCatalog loadDraftPinned(Path path) {
        return loadPinned(path, CANDIDATE_DRAFT_CATALOG_SHA256);
    }

    /** Parses a catalog and pins it to the expected external SHA-256. */
    public static ApprovedSeasonRewardCatalog loadPinned(Path path, String expectedSha256) {
        requireHash(expectedSha256, "catalogSha256");
        ApprovedSeasonRewardCatalog c = load(path);
        if (!expectedSha256.equals(c.catalogSha256)) throw new IllegalArgumentException("approved catalog SHA-256 mismatch");
        return c;
    }

    public String seasonId() { return seasonId; }
    public String catalogSha256() { return catalogSha256; }
    public String canonicalJson() { return canonicalJson; }
    public Map<Integer, ChapterOverlay> chapters() { return chapters; }
    public ChapterOverlay chapter(int chapterId) {
        ChapterOverlay c = chapters.get(chapterId);
        if (c == null) throw new IllegalArgumentException("approved catalog missing chapter " + chapterId);
        return c;
    }
    public String overlayJson(int chapterId) { return chapter(chapterId).canonicalOverlayJson(); }

    /** Verifies an existing frozen chapter against its exact approved overlay. */
    public void verifyFrozenChapter(SeasonModels.FrozenChapterRules rules) {
        Objects.requireNonNull(rules, "rules");
        if (!seasonId.equals(rules.seasonId())) throw new IllegalArgumentException("catalog season mismatch");
        ChapterOverlay expected = chapter(rules.chapterId());
        if (!expected.gameplayBindingHash().equals(rules.gameplayBindingHash())) throw new IllegalArgumentException("catalog gameplay binding mismatch C" + rules.chapterId());
        if (rules.rewardOverlay() == null) throw new IllegalArgumentException("missing approved overlay C" + rules.chapterId());
        String actual = rules.rewardOverlay().binding().contentHash();
        if (!expected.overlaySha256().equals(actual)) throw new IllegalArgumentException("catalog overlay mismatch C" + rules.chapterId());
    }

    /** Verifies every tracked chapter; QA/legacy ledgers without a catalog remain compatible when not supplied. */
    public void verifyLedger(SeasonLedger ledger) {
        if (!seasonId.equals(ledger.activeSeasonId())) throw new IllegalArgumentException("catalog season mismatch");
        for (int ch : ledger.trackedChapters()) verifyFrozenChapter(ledger.frozenRules(ch).orElseThrow());
    }

    public static void requireHash(String hash, String field) {
        if (hash == null || !hash.matches(HEX64)) throw new IllegalArgumentException("invalid " + field);
    }
}
