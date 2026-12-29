package io.wasteland.progression.later;

import io.wasteland.progression.Era2C8RouteBridge.CheckpointInput;
import io.wasteland.progression.fullseason.FullSeasonCompiler;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels.ChapterView;
import io.wasteland.progression.fullseason.FullSeasonModels.CompileResult;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
import io.wasteland.progression.fullseason.FullSeasonModels.GoalView;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.fullseason.FullSeasonModels.RewardCatalogEntry;
import io.wasteland.progression.fullseason.FullSeasonModels.SiteEntry;
import io.wasteland.progression.later.LaterChapterModels.CompiledLater;
import io.wasteland.progression.later.LaterChapterModels.LaterContent;
import io.wasteland.progression.later.LaterChapterModels.LaterGoal;
import io.wasteland.progression.later.LaterChapterModels.LaterRouteGeometry;
import io.wasteland.progression.later.LaterChapterModels.LaterSite;
import io.wasteland.progression.later.LaterSiteFixture.Binding;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.ChapterContentBinding;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Data-driven canonical compiler / freezer / strict decoder for C9-C16.
 *
 * <p>Each chapter is pinned by the signature in packets/CHAPTER-SIGNATURES.csv and by an exact canonical
 * match with reference/full-season-candidate.json through the existing {@link FullSeasonCompiler}. The
 * reward definition is archived read-only; the active ledger sharedPool is always empty. No second ledger
 * or persistent layer is introduced: the frozen payload lives in the existing {@link ChapterContentBinding}.
 */
public final class LaterCatalog {
    private LaterCatalog() {}

    private static final String REFUSED = "LATER_CATALOG_REFUSED: ";

    private static final Set<String> ROOT_KEYS = Set.of(
            "formatVersion", "seasonId", "sourceSeasonId", "schemaVersion", "sourceSchemaVersion",
            "manifestVersion", "sourceManifestSignature", "sourceCanonicalSignature", "mode", "worldName",
            "chapterId", "stageIds", "sites", "routeGeometry",
            "sourceChapterCanonicalJson", "sourceSignatureInputCanonicalJson", "sourceRewardDefinition");
    private static final Set<String> SOURCE_SIGNATURE_ROOT_KEYS = Set.of(
            "format", "seasonId", "schemaVersion", "manifestVersion", "worldName", "chapterId", "chapter",
            "relevantSites", "typedRewardCatalog", "policyRefs");
    private static final Set<String> SITE_KEYS = Set.of(
            "displayName", "worldName", "x", "y", "z", "sourceStatus", "npcId", "npcUuid");
    private static final Set<String> ROUTE_KEYS = Set.of(
            "checkpoints", "minX", "maxX", "minZ", "maxZ", "minY", "maxY",
            "centerX", "centerY", "centerZ", "discoverRadius", "activeRadius", "safeRadius");
    private static final Set<String> CHECKPOINT_KEYS = Set.of("x", "y", "z", "radius");
    private static final Set<String> SOURCE_SITE_KEYS = Set.of(
            "displayName", "hideBeforeDiscovery", "provenance", "status", "unlockChapterId",
            "worldName", "x", "y", "z");
    private static final Set<String> SOURCE_SITE_ALLOWED_KEYS = Set.of(
            "displayName", "hideBeforeDiscovery", "provenance", "status", "unlockChapterId",
            "worldName", "x", "y", "z", "siteDisclosureGate");

    private static final double MAX_COORD = 30_000_000.0;

    public static CompiledLater compile(int chapterId, Path sourceJson, Path fullSeasonJson,
                                        String ledgerSeasonId, LaterSiteFixture fixture) {
        return compileMode(chapterId, sourceJson, fullSeasonJson, ledgerSeasonId, fixture, false);
    }

    /**
     * Explicit production bindings: caller supplies ROOT-approved real coordinates/identities, not survey guesses.
     * The existing immutable binding carrier is reused; all coordinates are mandatory, QA identities refused.
     * Resolved confirmation is frozen independently of the unchanged signed source's archival TBD status.
     */
    public static CompiledLater compileProduction(int chapterId, Path sourceJson, Path fullSeasonJson,
                                                   String ledgerSeasonId, LaterSiteFixture confirmedBindings) {
        return compileMode(chapterId, sourceJson, fullSeasonJson, ledgerSeasonId, confirmedBindings, true);
    }

    private static CompiledLater compileMode(int chapterId, Path sourceJson, Path fullSeasonJson,
                                             String ledgerSeasonId, LaterSiteFixture fixture, boolean production) {
        Objects.requireNonNull(sourceJson, "sourceJson");
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        Objects.requireNonNull(fixture, "fixture");
        if (chapterId < LaterChapterModels.MIN_CHAPTER_ID || chapterId > LaterChapterModels.MAX_CHAPTER_ID) {
            throw refused("chapterId must be 9..16");
        }
        if (ledgerSeasonId == null || !ledgerSeasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw refused("invalid ledger seasonId");
        }
        String expectedSig = LaterChapterModels.EXPECTED_SIGNATURES.get(chapterId);
        if (expectedSig == null) throw refused("no pinned signature for chapter " + chapterId);

        Map<String, Object> sourceRaw = FullSeasonJson.readObjectFile(sourceJson);
        validateSourceRootKeys(sourceRaw);
        var manifest = FullSeasonLoader.load(fullSeasonJson);
        if (!"PRODUCTION_CANDIDATE".equals(manifest.mode()) || manifest.activationAllowedFlag()) {
            throw refused("full-season candidate must remain PRODUCTION_CANDIDATE with activationAllowed=false");
        }
        if (!LaterChapterModels.REQUIRED_WORLD.equals(manifest.worldName())) {
            throw refused("unexpected candidate world: " + manifest.worldName());
        }
        if (manifest.schemaVersion() != LaterChapterModels.SOURCE_SCHEMA_VERSION
                || !LaterChapterModels.MANIFEST_VERSION.equals(manifest.manifestVersion())
                || !LaterChapterModels.SOURCE_SEASON_ID.equals(manifest.seasonId())) {
            throw refused("full-season candidate identity mismatch");
        }
        ChapterView candidateChapter = findChapter(manifest, chapterId);
        CompileResult compileResult = FullSeasonCompiler.compile(manifest);
        if (!compileResult.chapter(chapterId).structuralDefectFree()) {
            throw refused("full-season candidate chapter " + chapterId + " has structural defects");
        }
        String compilerSig = FullSeasonCompiler.chapterSignature(manifest, candidateChapter);
        if (!expectedSig.equals(compilerSig)) {
            throw refused("compiler chapter signature differs from pinned signature for C" + chapterId);
        }

        if (!LaterChapterModels.SOURCE_SIGNATURE_FORMAT.equals(
                FullSeasonJson.reqString(sourceRaw, "format", "$.source"))) {
            throw refused("source format must be " + LaterChapterModels.SOURCE_SIGNATURE_FORMAT);
        }
        if (!manifest.seasonId().equals(FullSeasonJson.reqString(sourceRaw, "seasonId", "$.source"))
                || FullSeasonJson.reqInt(sourceRaw, "schemaVersion", "$.source") != manifest.schemaVersion()
                || !manifest.manifestVersion().equals(FullSeasonJson.reqString(sourceRaw, "manifestVersion", "$.source"))
                || !manifest.worldName().equals(FullSeasonJson.reqString(sourceRaw, "worldName", "$.source"))
                || FullSeasonJson.reqInt(sourceRaw, "chapterId", "$.source") != chapterId) {
            throw refused("source signature input identity mismatch");
        }

        Map<String, Object> sourceChapterRaw = FullSeasonJson.reqObject(sourceRaw, "chapter", "$.source");
        String sourceChapterCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceChapterRaw));
        String candidateChapterCanonical = FullSeasonJson.canonicalize(
                FullSeasonJson.deepCopy(candidateChapter.raw()));
        if (!sourceChapterCanonical.equals(candidateChapterCanonical)) {
            throw refused("source chapter differs from full-season candidate chapter " + chapterId);
        }
        List<LaterGoal> goals = parseAndValidateChapter(sourceChapterCanonical, chapterId);
        Set<String> referencedSites = referencedSiteRefs(goals);
        Set<String> npcSites = npcSiteRefs(goals);

        validateSourceSiteSet(sourceRaw, manifest, referencedSites);
        validateSourceCatalogAndPolicies(sourceRaw, manifest);

        String sourceCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceRaw));
        String sourceSignature = FullSeasonJson.sha256Hex(sourceCanonical);
        if (!sourceSignature.equals(expectedSig) || !sourceSignature.equals(compilerSig)) {
            throw refused("source canonical signature differs from pinned/compiler C" + chapterId + " signature");
        }

        if (production) {
            for (Binding b : fixture.bindings().values()) {
                if (!b.hasCoords() || !LaterSeasonPolicy.productionSiteIdentity(b.refId(), b.npcId(), b.npcUuid())) {
                    throw refused("production requires explicitly confirmed coordinates and non-QA identities: " + b.refId());
                }
            }
        }
        Map<String, LaterSite> sites = resolveSites(chapterId, sourceRaw, referencedSites, npcSites, fixture);
        if (production) {
            sites.replaceAll((ref, s) -> new LaterSite(s.refId(), s.displayName(), s.worldName(),
                    s.x(), s.y(), s.z(), "ROOT_CONFIRMED_PRODUCTION", s.npcId(), s.npcUuid()));
        }
        Map<String, LaterRouteGeometry> routeGeometry = requireRouteGeometry(goals, fixture);

        String sourceManifestSig;
        try {
            sourceManifestSig = manifest.manifestSignature();
        } catch (RuntimeException ex) {
            throw new IllegalStateException(REFUSED + "candidate manifest signature unavailable", ex);
        }
        Map<String, Object> sourceReward = asRewardMap(sourceChapterRaw.get("rewardDefinition"));
        LaterContent content = new LaterContent(
                LaterChapterModels.FORMAT_VERSION,
                ledgerSeasonId,
                manifest.seasonId(),
                LaterChapterModels.LEDGER_SCHEMA_VERSION,
                LaterChapterModels.SOURCE_SCHEMA_VERSION,
                manifest.manifestVersion(),
                sourceManifestSig,
                sourceSignature,
                production ? LaterChapterModels.MODE_PRODUCTION_CANONICAL : LaterChapterModels.MODE_TEST_ONLY_SYNTHETIC,
                LaterChapterModels.REQUIRED_WORLD,
                chapterId,
                stageIdsOf(sourceChapterRaw),
                sites,
                routeGeometry,
                sourceChapterCanonical,
                sourceCanonical,
                sourceReward);
        validateContent(content);

        String canonicalJson = FullSeasonJson.canonicalize(toRoot(content));
        byte[] bytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > io.wasteland.progression.season.SeasonModels.MAX_CHAPTER_CONTENT_BYTES) {
            throw refused("frozen content exceeds ledger byte limit: " + bytes.length);
        }
        FrozenChapterRules rules = FrozenChapterRules.freezeWithContent(
                ledgerSeasonId,
                LaterChapterModels.LEDGER_SCHEMA_VERSION,
                chapterId,
                LaterChapterModels.eraOf(chapterId),
                List.of(chapterId - 1),
                goals.stream().map(LaterGoal::toGoalSpec).toList(),
                Map.of(),
                manifest.manifestVersion(),
                LaterChapterModels.FORMAT_VERSION,
                bytes);
        LaterContent decoded = decodeFrozenRules(rules);
        String signature = rules.contentBindingOpt().orElseThrow().contentHash();
        return new CompiledLater(rules, decoded, signature, sourceSignature, canonicalJson);
    }

    public static CompiledLater compile(int chapterId, Path sourceJson, Path fullSeasonJson,
                                        LaterSiteFixture fixture) {
        var manifest = FullSeasonLoader.load(fullSeasonJson);
        return compile(chapterId, sourceJson, fullSeasonJson, manifest.seasonId(), fixture);
    }

    private static ChapterView findChapter(FullSeasonManifest manifest, int chapterId) {
        for (ChapterView c : manifest.chapters()) if (c.chapterId() == chapterId) return c;
        throw refused("full-season candidate has no chapter " + chapterId);
    }

    private static void validateSourceRootKeys(Map<String, Object> sourceRaw) {
        requireExactKeys(sourceRaw, SOURCE_SIGNATURE_ROOT_KEYS, "$.source");
    }

    private static List<LaterGoal> parseAndValidateChapter(String chapterCanonical, int chapterId) {
        Map<String, Object> raw = FullSeasonJson.parseObject(chapterCanonical, "source-chapter-" + chapterId);
        if (FullSeasonJson.reqInt(raw, "chapterId", "$.chapter") != chapterId
                || FullSeasonJson.reqInt(raw, "era", "$.chapter") != LaterChapterModels.eraOf(chapterId)
                || !List.of(chapterId - 1).equals(FullSeasonJson.reqIntList(raw, "prerequisites", "$.chapter"))) {
            throw refused("source chapter identity/era/prerequisites mismatch for C" + chapterId);
        }
        List<String> stageIds = FullSeasonJson.reqStringList(raw, "stageIds", "$.chapter");
        if (stageIds.isEmpty() || new TreeSet<>(stageIds).size() != stageIds.size()) {
            throw refused("invalid chapter stageIds");
        }
        Map<String, Object> reward = FullSeasonJson.reqObject(raw, "rewardDefinition", "$.chapter");
        if (reward.isEmpty()) throw refused("source rewardDefinition archive must not be empty");
        List<LaterGoal> goals = LaterChapterModels.parseGoals(chapterCanonical, chapterId);
        if (goals.isEmpty()) throw refused("chapter has no goals");
        int mandatoryWeight = 0;
        Set<String> ids = new TreeSet<>();
        Set<Integer> mandatoryStages = new TreeSet<>();
        for (LaterGoal g : goals) {
            if (!ids.add(g.goalId())) throw refused("duplicate goalId: " + g.goalId());
            if (g.stageIndex() < 1 || g.stageIndex() > stageIds.size()) {
                throw refused("stageIndex outside chapter stages: " + g.goalId());
            }
            g.toGoalSpec(); // validates ledger kind, target, mandatory weight shape
            if (g.mandatory()) {
                mandatoryWeight += g.weightPct();
                mandatoryStages.add(g.stageIndex());
            }
        }
        if (mandatoryWeight != 100) throw refused("mandatory weights must sum to 100 for C" + chapterId
                + ", got " + mandatoryWeight);
        for (int s = 1; s <= stageIds.size(); s++) {
            if (!mandatoryStages.contains(s)) throw refused("stage " + s + " has no mandatory goal");
        }
        return goals;
    }

    private static Set<String> referencedSiteRefs(List<LaterGoal> goals) {
        TreeSet<String> out = new TreeSet<>();
        for (LaterGoal g : goals) out.addAll(g.siteRefs());
        return Collections.unmodifiableSet(out);
    }

    private static Set<String> npcSiteRefs(List<LaterGoal> goals) {
        TreeSet<String> out = new TreeSet<>();
        for (LaterGoal g : goals) {
            if (g.operationKind() == OperationKind.NPC_INTERACT) out.addAll(g.siteRefs());
        }
        return out;
    }

    private static void validateSourceSiteSet(Map<String, Object> sourceRaw, FullSeasonManifest manifest, Set<String> referenced) {
        Map<String, Object> sourceSites = FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.source");
        if (!sourceSites.keySet().equals(referenced)) {
            throw refused("source relevantSites must equal exactly the sites referenced by chapter goals");
        }
        for (String refId : referenced) {
            SiteEntry entry = manifest.siteRegistry().get(refId);
            if (entry == null) throw refused("candidate site registry missing " + refId);
            Map<String, Object> sourceSite = FullSeasonJson.asObject(
                    sourceSites.get(refId), "$.source.relevantSites." + refId);
            requireExactKeysExcept(sourceSite, SOURCE_SITE_KEYS, SOURCE_SITE_ALLOWED_KEYS,
                    "$.source.relevantSites." + refId);
            String a = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceSite));
            String b = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(entry.raw()));
            if (!a.equals(b)) throw refused("source relevantSites differs from candidate registry for " + refId);
        }
    }

    private static void validateSourceCatalogAndPolicies(Map<String, Object> sourceRaw, FullSeasonManifest manifest) {
        Map<String, Object> sourceCatalog = FullSeasonJson.reqObject(sourceRaw, "typedRewardCatalog", "$.source");
        TreeMap<String, Object> manifestCatalog = new TreeMap<>();
        for (var e : manifest.rewardCatalog().entrySet()) {
            RewardCatalogEntry entry = e.getValue();
            manifestCatalog.put(e.getKey(), entry.raw());
        }
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceCatalog))
                .equals(FullSeasonJson.canonicalize(manifestCatalog))) {
            throw refused("source typedRewardCatalog differs from candidate reward catalog");
        }
        Map<String, Object> sourcePolicies = FullSeasonJson.reqObject(sourceRaw, "policyRefs", "$.source");
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourcePolicies))
                .equals(FullSeasonJson.canonicalize(manifest.policyRefs()))) {
            throw refused("source policyRefs differ from candidate policyRefs");
        }
        validatePolicyRefs(sourcePolicies);
    }

    private static Map<String, LaterSite> resolveSites(int chapterId, Map<String, Object> sourceRaw,
                                                       Set<String> referenced, Set<String> npcSites,
                                                       LaterSiteFixture fixture) {
        Map<String, Object> sourceSitesRaw = FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.source");
        if (!fixture.bindings().keySet().equals(referenced)) {
            throw refused("fixture bindings must cover exactly the chapter's referenced sites");
        }
        Map<String, LaterSite> out = new TreeMap<>();
        for (String refId : referenced) {
            Map<String, Object> src = FullSeasonJson.asObject(sourceSitesRaw.get(refId),
                    "$.source.relevantSites." + refId);
            Binding b = fixture.binding(refId);
            if (b == null) throw refused("missing fixture binding for site " + refId);
            boolean npc = npcSites.contains(refId);
            if (npc && !b.hasNpc()) throw refused("NPC site requires explicit npcId + npcUuid: " + refId);
            if (!npc && b.hasNpc()) throw refused("non-NPC site must not carry NPC identity: " + refId);
            String status = FullSeasonJson.reqString(src, "status", "$.source.relevantSites." + refId);
            String display = FullSeasonJson.reqString(src, "displayName", "$.source.relevantSites." + refId);
            String sw = FullSeasonJson.optNullableString(src, "worldName", "$.source.relevantSites." + refId);
            Double sx = FullSeasonJson.optNullableDouble(src, "x", "$.source.relevantSites." + refId);
            Double sy = FullSeasonJson.optNullableDouble(src, "y", "$.source.relevantSites." + refId);
            Double sz = FullSeasonJson.optNullableDouble(src, "z", "$.source.relevantSites." + refId);
            boolean canonicalHasCoords = sw != null && sx != null && sy != null && sz != null;
            boolean canonicalAny = sw != null || sx != null || sy != null || sz != null;
            if (!canonicalHasCoords && canonicalAny) {
                throw refused("partially specified canonical site coordinates: " + refId);
            }
            double x;
            double y;
            double z;
            if (canonicalHasCoords) {
                if (!LaterChapterModels.REQUIRED_WORLD.equals(sw)) {
                    throw refused("canonical site world mismatch: " + refId);
                }
                if (b.hasCoords() && (Double.compare(b.x(), sx) != 0
                        || Double.compare(b.y(), sy) != 0 || Double.compare(b.z(), sz) != 0)) {
                    throw refused("fixture coordinates differ from pinned canonical site: " + refId);
                }
                x = sx;
                y = sy;
                z = sz;
            } else {
                if ("TBD_FIELD_SURVEY".equals(status) || "CANDIDATE_NOT_AUTHORIZED".equals(status)) {
                    if (b == null || !b.hasCoords()) {
                        throw refused("TBD/candidate site requires explicit Root-confirmed fixture coordinates: " + refId);
                    }
                } else if (!b.hasCoords()) {
                    throw refused("site without canonical coordinates requires fixture coordinates: " + refId);
                }
                x = b.x();
                y = b.y();
                z = b.z();
            }
            requireFinite(x, y, z);
            out.put(refId, new LaterSite(
                    refId, display, LaterChapterModels.REQUIRED_WORLD, x, y, z,
                    status, npc ? b.npcId() : null, npc ? b.npcUuid() : null));
        }
        return out;
    }

    private static Map<String, LaterRouteGeometry> requireRouteGeometry(List<LaterGoal> goals,
                                                                         LaterSiteFixture fixture) {
        TreeSet<String> routeGoals = new TreeSet<>();
        for (LaterGoal g : goals) {
            if (g.operationKind() == OperationKind.BOAT_ROUTE_RUN
                    || g.operationKind() == OperationKind.VOYAGE_WATER_CHUNKS) {
                routeGoals.add(g.goalId());
            }
        }
        if (!fixture.routeGeometry().keySet().equals(routeGoals)) {
            throw refused("fixture routeGeometry must cover exactly route/voyage goals: expected " + routeGoals);
        }
        return new TreeMap<>(fixture.routeGeometry());
    }

    private static List<String> stageIdsOf(Map<String, Object> chapterRaw) {
        return FullSeasonJson.reqStringList(chapterRaw, "stageIds", "$.chapter");
    }

    private static Map<String, Object> asRewardMap(Object raw) {
        Object copy = FullSeasonJson.deepCopy(raw);
        if (copy instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> out = (Map<String, Object>) m;
            return out;
        }
        return Collections.emptyMap();
    }

    private static void validatePolicyRefs(Map<String, Object> p) {
        expectPolicy(p, "noSecondLedger", true);
        expectPolicy(p, "preserveLegacyP1StateAndDailyPools", true);
        expectPolicy(p, "preservePlayerResearchAndItems", true);
        expectPolicy(p, "requireBloodMoonWait", false);
        expectPolicy(p, "requireCalendarWait", false);
        expectPolicy(p, "requireMultiPlayer", false);
        expectPolicy(p, "singlePlayerCanReachFull100", true);
        expectPolicy(p, "noFifthDifficulty", true);
        expectPolicy(p, "noFifthEra", true);
        expectPolicy(p, "noMandatoryUnopenedDimension", true);
        expectPolicy(p, "noMythicMobsRequired", true);
        expectPolicy(p, "nativeWarpUnchanged1219", true);
        expectPolicy(p, "noResourceWorldOrMapResetInP3", true);
        if (!"3/1/1 (C4, C8, C12, C16; fillEmptyRanks=false)".equals(
                FullSeasonJson.reqString(p, "eraTop3CoordCouponPolicy", "$.policyRefs"))) {
            throw refused("policyRefs eraTop3CoordCouponPolicy changed");
        }
        if (FullSeasonJson.reqInt(p, "finalDifficultyIndex", "$.policyRefs") != 3
                || FullSeasonJson.reqInt(p, "maxConcurrentActivityLeases", "$.policyRefs") != 1) {
            throw refused("policyRefs difficulty/lease policy changed");
        }
        if (p.get("tpaCooldownCouponHoldingCap") != null) {
            throw refused("policyRefs tpaCooldownCouponHoldingCap must be null");
        }
    }

    private static void expectPolicy(Map<String, Object> p, String key, boolean expected) {
        if (!p.containsKey(key) || FullSeasonJson.reqBoolean(p, key, "$.policyRefs") != expected) {
            throw refused("policyRefs." + key + " must be " + expected);
        }
    }

    private static void validateContent(LaterContent c) {
        if (!LaterChapterModels.FORMAT_VERSION.equals(c.formatVersion())) throw refused("formatVersion mismatch");
        if (!LaterChapterModels.MODE_TEST_ONLY_SYNTHETIC.equals(c.mode())
                && !LaterChapterModels.MODE_PRODUCTION_CANONICAL.equals(c.mode())) {
            throw refused("unknown content mode");
        }
        if (LaterChapterModels.MODE_PRODUCTION_CANONICAL.equals(c.mode())) {
            for (LaterSite site : c.sites().values()) {
                if (!"ROOT_CONFIRMED_PRODUCTION".equals(site.sourceStatus())
                        || !LaterSeasonPolicy.productionSiteIdentity(site.refId(), site.npcId(), site.npcUuid())) {
                    throw refused("production synthetic site/NPC identity");
                }
            }
        }
        if (!LaterChapterModels.REQUIRED_WORLD.equals(c.worldName())) throw refused("world must be wasteland");
        if (c.seasonId() == null || !c.seasonId().matches("[A-Za-z0-9_-]{1,64}")) throw refused("invalid seasonId");
        if (!LaterChapterModels.SOURCE_SEASON_ID.equals(c.sourceSeasonId())) throw refused("sourceSeasonId mismatch");
        if (c.schemaVersion() != LaterChapterModels.LEDGER_SCHEMA_VERSION) throw refused("schemaVersion must be 1");
        if (c.sourceSchemaVersion() != LaterChapterModels.SOURCE_SCHEMA_VERSION) {
            throw refused("sourceSchemaVersion must be 2");
        }
        if (!LaterChapterModels.MANIFEST_VERSION.equals(c.manifestVersion())) throw refused("manifestVersion mismatch");
        if (c.sourceManifestSignature() == null || !c.sourceManifestSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceManifestSignature");
        }
        if (c.sourceCanonicalSignature() == null || !c.sourceCanonicalSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceCanonicalSignature");
        }
        int expectedEra = LaterChapterModels.eraOf(c.chapterId());
        Map<String, Object> chapterRaw = FullSeasonJson.parseObject(c.sourceChapterCanonicalJson(), "frozen-source-chapter");
        if (FullSeasonJson.reqInt(chapterRaw, "chapterId", "$.chapter") != c.chapterId()
                || FullSeasonJson.reqInt(chapterRaw, "era", "$.chapter") != expectedEra
                || !List.of(c.chapterId() - 1).equals(FullSeasonJson.reqIntList(chapterRaw, "prerequisites", "$.chapter"))) {
            throw refused("frozen source chapter identity mismatch");
        }
        if (!c.stageIds().equals(stageIdsOf(chapterRaw))) throw refused("frozen stageIds mismatch");
        if (!FullSeasonJson.canonicalize(chapterRaw).equals(c.sourceChapterCanonicalJson())) {
            throw refused("frozen source chapter archive is not canonical");
        }
        List<LaterGoal> goals = LaterChapterModels.parseGoals(c.sourceChapterCanonicalJson(), c.chapterId());
        if (goals.isEmpty()) throw refused("frozen chapter has no goals");
        Set<Integer> mandatoryStages = new TreeSet<>();
        int mandatoryWeight = 0;
        Set<String> ids = new TreeSet<>();
        for (LaterGoal g : goals) {
            if (!ids.add(g.goalId())) throw refused("duplicate frozen goalId: " + g.goalId());
            g.toGoalSpec();
            if (g.mandatory()) {
                mandatoryWeight += g.weightPct();
                mandatoryStages.add(g.stageIndex());
            }
        }
        if (mandatoryWeight != 100) throw refused("frozen mandatory weight sum must be 100");
        for (int s = 1; s <= c.stageIds().size(); s++) {
            if (!mandatoryStages.contains(s)) throw refused("frozen stage " + s + " has no mandatory goal");
        }
        Map<String, Object> archiveReward = FullSeasonJson.reqObject(chapterRaw, "rewardDefinition", "$.chapter");
        if (archiveReward.isEmpty()
                || !FullSeasonJson.canonicalize(archiveReward)
                .equals(FullSeasonJson.canonicalize(c.sourceRewardDefinition()))) {
            throw refused("frozen sourceRewardDefinition disagrees with source chapter archive");
        }

        Map<String, Object> sigRoot = FullSeasonJson.parseObject(
                c.sourceSignatureInputCanonicalJson(), "frozen-signature-source");
        requireExactKeys(sigRoot, SOURCE_SIGNATURE_ROOT_KEYS, "frozen-signature-source");
        String sigCanonical = FullSeasonJson.canonicalize(sigRoot);
        if (!sigCanonical.equals(c.sourceSignatureInputCanonicalJson())) {
            throw refused("frozen signature source archive is not canonical");
        }
        if (!FullSeasonJson.sha256Hex(sigCanonical).equals(c.sourceCanonicalSignature())) {
            throw refused("sourceCanonicalSignature does not match signature source archive");
        }
        if (!LaterChapterModels.SOURCE_SIGNATURE_FORMAT.equals(
                FullSeasonJson.reqString(sigRoot, "format", "frozen-signature-source"))
                || !LaterChapterModels.SOURCE_SEASON_ID.equals(
                FullSeasonJson.reqString(sigRoot, "seasonId", "frozen-signature-source"))
                || FullSeasonJson.reqInt(sigRoot, "schemaVersion", "frozen-signature-source")
                != LaterChapterModels.SOURCE_SCHEMA_VERSION
                || !LaterChapterModels.MANIFEST_VERSION.equals(
                FullSeasonJson.reqString(sigRoot, "manifestVersion", "frozen-signature-source"))
                || !LaterChapterModels.REQUIRED_WORLD.equals(
                FullSeasonJson.reqString(sigRoot, "worldName", "frozen-signature-source"))
                || FullSeasonJson.reqInt(sigRoot, "chapterId", "frozen-signature-source") != c.chapterId()) {
            throw refused("frozen signature source identity mismatch");
        }
        Map<String, Object> sigChapter = FullSeasonJson.reqObject(sigRoot, "chapter", "frozen-signature-source");
        if (!FullSeasonJson.canonicalize(sigChapter).equals(c.sourceChapterCanonicalJson())) {
            throw refused("frozen signature source chapter differs from frozen source chapter archive");
        }
        Map<String, Object> sigSites = FullSeasonJson.reqObject(sigRoot, "relevantSites", "frozen-signature-source");
        if (!sigSites.keySet().equals(c.sites().keySet())) {
            throw refused("frozen sites must equal signature-source relevantSites");
        }
        if (FullSeasonJson.reqObject(sigRoot, "typedRewardCatalog", "frozen-signature-source").isEmpty()) {
            throw refused("frozen signature source typedRewardCatalog must not be empty");
        }
        validatePolicyRefs(FullSeasonJson.reqObject(sigRoot, "policyRefs", "frozen-signature-source"));
        validateSiteArchive(sigSites, c, npcSiteRefs(goals));

        TreeSet<String> routeGoals = new TreeSet<>();
        for (LaterGoal g : goals) {
            if (g.operationKind() == OperationKind.BOAT_ROUTE_RUN
                    || g.operationKind() == OperationKind.VOYAGE_WATER_CHUNKS) {
                routeGoals.add(g.goalId());
            }
        }
        if (!routeGoals.equals(c.routeGeometry().keySet())) {
            throw refused("frozen routeGeometry keys must equal route/voyage goals");
        }
    }

    private static void validateSiteArchive(Map<String, Object> sigSites, LaterContent c, Set<String> npcSites) {
        for (var e : c.sites().entrySet()) {
            String refId = e.getKey();
            LaterSite site = e.getValue();
            Map<String, Object> raw = FullSeasonJson.asObject(sigSites.get(refId),
                    "frozen-source.relevantSites." + refId);
            requireExactKeysExcept(raw, SOURCE_SITE_KEYS, SOURCE_SITE_ALLOWED_KEYS,
                    "frozen-source.relevantSites." + refId);
            String rawStatus = FullSeasonJson.reqString(raw, "status", "frozen-site");
            String rawDisplay = FullSeasonJson.reqString(raw, "displayName", "frozen-site");
            if (site == null || !refId.equals(site.refId())
                    || !(LaterChapterModels.MODE_PRODUCTION_CANONICAL.equals(c.mode())
                            ? "ROOT_CONFIRMED_PRODUCTION".equals(site.sourceStatus())
                            : rawStatus.equals(site.sourceStatus()))
                    || !rawDisplay.equals(site.displayName())
                    || !LaterChapterModels.REQUIRED_WORLD.equals(site.worldName())
                    || !finite(site.x(), site.y(), site.z())) {
                throw refused("frozen site invalid: " + refId);
            }
            boolean npc = npcSites.contains(refId);
            if (npc != site.hasNpcBinding()) throw refused("frozen NPC binding mismatch: " + refId);
            if (site.hasNpcBinding() && !site.npcId().matches("[A-Za-z0-9_.:-]{1,64}")) {
                throw refused("invalid frozen npcId: " + refId);
            }
            String rw = FullSeasonJson.optNullableString(raw, "worldName", "frozen-site");
            Double rx = FullSeasonJson.optNullableDouble(raw, "x", "frozen-site");
            Double ry = FullSeasonJson.optNullableDouble(raw, "y", "frozen-site");
            Double rz = FullSeasonJson.optNullableDouble(raw, "z", "frozen-site");
            boolean has = rw != null && rx != null && ry != null && rz != null;
            boolean any = rw != null || rx != null || ry != null || rz != null;
            if (!has && any) throw refused("partial canonical coordinates in source site: " + refId);
            if (has) {
                if (!site.worldName().equals(rw) || Double.compare(site.x(), rx) != 0
                        || Double.compare(site.y(), ry) != 0 || Double.compare(site.z(), rz) != 0) {
                    throw refused("frozen site differs from pinned canonical coordinates: " + refId);
                }
            } else if (!"TBD_FIELD_SURVEY".equals(rawStatus)
                    && !"CANDIDATE_NOT_AUTHORIZED".equals(rawStatus)) {
                throw refused("non-TBD canonical site missing coordinates: " + refId);
            }
        }
    }

    // ------------------------------------------------------------------ decode

    public static LaterContent decodeFrozenRules(FrozenChapterRules rules) {
        Objects.requireNonNull(rules, "rules");
        int chapterId = rules.chapterId();
        if (chapterId < LaterChapterModels.MIN_CHAPTER_ID || chapterId > LaterChapterModels.MAX_CHAPTER_ID) {
            throw refused("not a later chapter id: " + chapterId);
        }
        int expectedEra = LaterChapterModels.eraOf(chapterId);
        if (rules.era() != expectedEra || !List.of(chapterId - 1).equals(rules.prerequisites())) {
            throw refused("frozen rules are not C" + chapterId + " / era " + expectedEra + " / prereq ["
                    + (chapterId - 1) + "]");
        }
        ChapterContentBinding binding = rules.contentBindingOpt()
                .orElseThrow(() -> refused("chapter " + chapterId + " has no frozen content binding"));
        if (!LaterChapterModels.FORMAT_VERSION.equals(binding.contentFormat())) {
            throw refused("unsupported later content format: " + binding.contentFormat());
        }
        ChapterContentBinding verified = ChapterContentBinding.decodeAndVerify(
                rules.rulesHash(), binding.manifestVersion(), binding.contentFormat(),
                binding.canonicalPayloadBase64(), binding.contentHash(), binding.combinedBindingHash());
        String json = verified.canonicalPayloadUtf8();
        Map<String, Object> root = FullSeasonJson.parseObject(json, "frozen-later-chapter");
        LaterContent content = fromRoot(root);
        validateContent(content);
        if (content.chapterId() != chapterId || !content.seasonId().equals(rules.seasonId())
                || !content.manifestVersion().equals(verified.manifestVersion())
                || content.schemaVersion() != rules.schemaVersion()
                || content.worldName() == null) {
            throw refused("frozen content chapter/season/schema/manifestVersion mismatch with core rules");
        }
        List<GoalSpec> specs = content.goals().stream().map(LaterGoal::toGoalSpec).toList();
        if (!specs.equals(rules.goals())) throw refused("frozen content goals mismatch with core rules");
        if (!rules.sharedPool().isEmpty()) {
            throw refused("later slice must keep draft reward pool inactive (empty core sharedPool)");
        }
        FrozenChapterRules canonicalCore = FrozenChapterRules.freeze(
                rules.seasonId(), rules.schemaVersion(), chapterId, expectedEra,
                List.of(chapterId - 1), specs, Map.of());
        if (!canonicalCore.rulesHash().equals(rules.rulesHash())) {
            throw refused("core rulesHash is not the canonical later C" + chapterId + " hash");
        }
        if (!FullSeasonJson.canonicalize(toRoot(content)).equals(json)) {
            throw refused("later frozen content is not canonical JSON");
        }
        return content;
    }

    public static LaterContent decodeFromLedger(SeasonLedger ledger, int chapterId) {
        Objects.requireNonNull(ledger, "ledger");
        FrozenChapterRules rules = ledger.frozenRules(chapterId)
                .orElseThrow(() -> refused("chapter " + chapterId + " is not tracked/frozen in this ledger"));
        return decodeFrozenRules(rules);
    }

    private static Map<String, Object> toRoot(LaterContent c) {
        LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("formatVersion", c.formatVersion());
        root.put("seasonId", c.seasonId());
        root.put("sourceSeasonId", c.sourceSeasonId());
        root.put("schemaVersion", num(c.schemaVersion()));
        root.put("sourceSchemaVersion", num(c.sourceSchemaVersion()));
        root.put("manifestVersion", c.manifestVersion());
        root.put("sourceManifestSignature", c.sourceManifestSignature());
        root.put("sourceCanonicalSignature", c.sourceCanonicalSignature());
        root.put("mode", c.mode());
        root.put("worldName", c.worldName());
        root.put("chapterId", num(c.chapterId()));
        root.put("stageIds", new ArrayList<Object>(c.stageIds()));

        LinkedHashMap<String, Object> sites = new LinkedHashMap<>();
        for (LaterSite s : new TreeMap<>(c.sites()).values()) {
            LinkedHashMap<String, Object> sm = new LinkedHashMap<>();
            sm.put("displayName", s.displayName());
            sm.put("worldName", s.worldName());
            sm.put("x", dnum(s.x()));
            sm.put("y", dnum(s.y()));
            sm.put("z", dnum(s.z()));
            sm.put("sourceStatus", s.sourceStatus());
            sm.put("npcId", s.npcId());
            sm.put("npcUuid", s.npcUuid() == null ? null : s.npcUuid().toString());
            sites.put(s.refId(), sm);
        }
        root.put("sites", sites);

        LinkedHashMap<String, Object> routes = new LinkedHashMap<>();
        for (var e : new TreeMap<>(c.routeGeometry()).entrySet()) {
            LaterRouteGeometry g = e.getValue();
            LinkedHashMap<String, Object> rm = new LinkedHashMap<>();
            List<Object> cps = new ArrayList<>();
            for (CheckpointInput cp : g.checkpoints()) {
                LinkedHashMap<String, Object> cm = new LinkedHashMap<>();
                cm.put("x", num(cp.x()));
                cm.put("y", num(cp.y()));
                cm.put("z", num(cp.z()));
                cm.put("radius", num(cp.radius()));
                cps.add(cm);
            }
            rm.put("checkpoints", cps);
            rm.put("minX", num(g.minX()));
            rm.put("maxX", num(g.maxX()));
            rm.put("minZ", num(g.minZ()));
            rm.put("maxZ", num(g.maxZ()));
            rm.put("minY", num(g.minY()));
            rm.put("maxY", num(g.maxY()));
            rm.put("centerX", num(g.centerX()));
            rm.put("centerY", num(g.centerY()));
            rm.put("centerZ", num(g.centerZ()));
            rm.put("discoverRadius", num(g.discoverRadius()));
            rm.put("activeRadius", num(g.activeRadius()));
            rm.put("safeRadius", num(g.safeRadius()));
            routes.put(e.getKey(), rm);
        }
        root.put("routeGeometry", routes);

        root.put("sourceChapterCanonicalJson", c.sourceChapterCanonicalJson());
        root.put("sourceSignatureInputCanonicalJson", c.sourceSignatureInputCanonicalJson());
        root.put("sourceRewardDefinition", FullSeasonJson.deepCopy(c.sourceRewardDefinition()));
        return root;
    }

    @SuppressWarnings("unchecked")
    private static LaterContent fromRoot(Map<String, Object> root) {
        requireExactKeys(root, ROOT_KEYS, "frozen later root");
        String formatVersion = FullSeasonJson.reqString(root, "formatVersion", "$");
        String seasonId = FullSeasonJson.reqString(root, "seasonId", "$");
        String sourceSeasonId = FullSeasonJson.reqString(root, "sourceSeasonId", "$");
        int schemaVersion = FullSeasonJson.reqInt(root, "schemaVersion", "$");
        int sourceSchemaVersion = FullSeasonJson.reqInt(root, "sourceSchemaVersion", "$");
        String manifestVersion = FullSeasonJson.reqString(root, "manifestVersion", "$");
        String sourceManifestSignature = FullSeasonJson.reqString(root, "sourceManifestSignature", "$");
        String sourceCanonicalSignature = FullSeasonJson.reqString(root, "sourceCanonicalSignature", "$");
        String mode = FullSeasonJson.reqString(root, "mode", "$");
        String worldName = FullSeasonJson.reqString(root, "worldName", "$");
        int chapterId = FullSeasonJson.reqInt(root, "chapterId", "$");
        List<String> stageIds = FullSeasonJson.reqStringList(root, "stageIds", "$");

        Map<String, Object> sitesRaw = FullSeasonJson.reqObject(root, "sites", "$");
        Map<String, LaterSite> sites = new TreeMap<>();
        for (var e : sitesRaw.entrySet()) {
            String sp = "$.sites." + e.getKey();
            Map<String, Object> so = FullSeasonJson.asObject(e.getValue(), sp);
            requireExactKeys(so, SITE_KEYS, sp);
            Double x = FullSeasonJson.optNullableDouble(so, "x", sp);
            Double y = FullSeasonJson.optNullableDouble(so, "y", sp);
            Double z = FullSeasonJson.optNullableDouble(so, "z", sp);
            if (x == null || y == null || z == null) throw refused("frozen site missing coordinates: " + e.getKey());
            String npcId = FullSeasonJson.optNullableString(so, "npcId", sp);
            String npcUuidStr = FullSeasonJson.optNullableString(so, "npcUuid", sp);
            UUID npcUuid;
            try {
                npcUuid = npcUuidStr == null ? null : UUID.fromString(npcUuidStr);
            } catch (IllegalArgumentException ex) {
                throw refused("invalid frozen site npcUuid: " + e.getKey());
            }
            sites.put(e.getKey(), new LaterSite(
                    e.getKey(),
                    FullSeasonJson.reqString(so, "displayName", sp),
                    FullSeasonJson.reqString(so, "worldName", sp),
                    x, y, z,
                    FullSeasonJson.reqString(so, "sourceStatus", sp),
                    npcId, npcUuid));
        }

        Map<String, Object> routesRaw = FullSeasonJson.reqObject(root, "routeGeometry", "$");
        Map<String, LaterRouteGeometry> routes = new TreeMap<>();
        for (var e : routesRaw.entrySet()) {
            String rp = "$.routeGeometry." + e.getKey();
            Map<String, Object> ro = FullSeasonJson.asObject(e.getValue(), rp);
            requireExactKeys(ro, ROUTE_KEYS, rp);
            List<Object> cpRaw = FullSeasonJson.reqArray(ro, "checkpoints", rp);
            List<CheckpointInput> cps = new ArrayList<>();
            for (int i = 0; i < cpRaw.size(); i++) {
                Map<String, Object> co = FullSeasonJson.asObject(cpRaw.get(i), rp + ".checkpoints[" + i + "]");
                requireExactKeys(co, CHECKPOINT_KEYS, rp + ".checkpoints[" + i + "]");
                cps.add(new CheckpointInput(
                        FullSeasonJson.reqInt(co, "x", rp),
                        FullSeasonJson.reqInt(co, "y", rp),
                        FullSeasonJson.reqInt(co, "z", rp),
                        FullSeasonJson.reqInt(co, "radius", rp)));
            }
            routes.put(e.getKey(), new LaterRouteGeometry(
                    cps,
                    FullSeasonJson.reqInt(ro, "minX", rp),
                    FullSeasonJson.reqInt(ro, "maxX", rp),
                    FullSeasonJson.reqInt(ro, "minZ", rp),
                    FullSeasonJson.reqInt(ro, "maxZ", rp),
                    FullSeasonJson.reqInt(ro, "minY", rp),
                    FullSeasonJson.reqInt(ro, "maxY", rp),
                    FullSeasonJson.reqInt(ro, "centerX", rp),
                    FullSeasonJson.reqInt(ro, "centerY", rp),
                    FullSeasonJson.reqInt(ro, "centerZ", rp),
                    FullSeasonJson.reqInt(ro, "discoverRadius", rp),
                    FullSeasonJson.reqInt(ro, "activeRadius", rp),
                    FullSeasonJson.reqInt(ro, "safeRadius", rp)));
        }

        String sourceChapterCanonicalJson = FullSeasonJson.reqString(root, "sourceChapterCanonicalJson", "$");
        String sourceSignatureInputCanonicalJson = FullSeasonJson.reqString(
                root, "sourceSignatureInputCanonicalJson", "$");
        Map<String, Object> sourceReward = FullSeasonJson.reqObject(root, "sourceRewardDefinition", "$");
        return new LaterContent(formatVersion, seasonId, sourceSeasonId, schemaVersion, sourceSchemaVersion,
                manifestVersion, sourceManifestSignature, sourceCanonicalSignature, mode, worldName,
                chapterId, stageIds, sites, routes, sourceChapterCanonicalJson,
                sourceSignatureInputCanonicalJson, (Map<String, Object>) FullSeasonJson.deepCopy(sourceReward));
    }

    // ------------------------------------------------------------------ helpers

    private static void requireExactKeysExcept(Map<String, Object> obj, Set<String> required,
                                               Set<String> allowed, String path) {
        for (String key : obj.keySet()) {
            if (!allowed.contains(key)) throw refused("unknown field at " + path + "." + key);
        }
        for (String key : required) {
            if (!obj.containsKey(key)) throw refused("missing field at " + path + "." + key);
        }
    }

    private static void requireExactKeys(Map<String, Object> obj, Set<String> allowed, String path) {
        requireExactKeysExcept(obj, allowed, allowed, path);
    }

    private static boolean finite(double... values) {
        for (double v : values) if (!Double.isFinite(v) || Math.abs(v) > MAX_COORD) return false;
        return true;
    }

    private static void requireFinite(double... values) {
        if (!finite(values)) throw refused("non-finite or out-of-range frozen coordinates");
    }

    private static FullSeasonJson.Num num(int value) {
        return new FullSeasonJson.Num(Integer.toString(value));
    }

    private static FullSeasonJson.Num dnum(double value) {
        return new FullSeasonJson.Num(Double.toString(value));
    }

    private static IllegalStateException refused(String detail) {
        return new IllegalStateException(REFUSED + detail);
    }
}
