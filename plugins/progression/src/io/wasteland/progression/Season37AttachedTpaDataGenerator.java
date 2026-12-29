package io.wasteland.progression;

import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1JsonLoader;
import io.wasteland.progression.era1.Era1Models;
import io.wasteland.progression.fullseason.FullSeasonCompiler;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Task-37 deterministic generator for the attached-TPA Era I candidate data
 * (reference/era1-p3-b1-rev3-tpa-attached.json) from the untouched frozen baseline
 * resources/era1-content.json.
 *
 * Transformation is purely mechanical and replayable:
 * 1. Removes every TPA_COOLDOWN_COUPON choice option from tier10/tier35 choices.
 * 2. Replaces each removed option with a balanced, non-TPA vanilla-material option of the same
 *    tier (no tech-jump / no blindbox / no land rewards) so every tier keeps >= 2 options.
 * 3. Adds exactly {"TPA_COOLDOWN_COUPON": 9} to tier10AttachedEntitlements and exactly
 *    {"TPA_COOLDOWN_COUPON": 18} to tier35AttachedEntitlements of every chapter.
 * 4. Bumps manifestVersion to p3-b1-rev3-tpa-attached-37; the baseline file and its frozen hashes
 *    are never modified.
 */
public final class Season37AttachedTpaDataGenerator {

    private Season37AttachedTpaDataGenerator() {}

    public static Era1Models.ChapterRewardDefinition attachToRewardDefinition(Era1Models.ChapterRewardDefinition rd) {
        return new Era1Models.ChapterRewardDefinition(
                rd.sharedPool(),
                stripTpaAndRebalance(rd.tier10Choices(), 10, rd.sharedPool()),
                stripTpaAndRebalance(rd.tier35Choices(), 35, rd.sharedPool()),
                rd.guaranteedMementoId(),
                rd.guaranteedMementoLabel(),
                rd.eraRankCoordCouponPolicy(),
                rd.oneTierChoiceOnly(),
                rd.noCouponHoldingCap(),
                rd.landRewardsPending12(),
                Map.of("TPA_COOLDOWN_COUPON", io.wasteland.progression.season.TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS),
                Map.of("TPA_COOLDOWN_COUPON", io.wasteland.progression.season.TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS));
    }

    private static List<Era1Models.RewardChoiceOption> stripTpaAndRebalance(
            List<Era1Models.RewardChoiceOption> choices, int tierMinScore, Map<String, Integer> sharedPool) {
        List<Era1Models.RewardChoiceOption> out = new ArrayList<>();
        int replacementSeq = 0;
        for (Era1Models.RewardChoiceOption opt : choices) {
            if (opt.rewards().containsKey("TPA_COOLDOWN_COUPON")) {
                replacementSeq++;
                out.add(balancedReplacement(opt.choiceId(), tierMinScore, replacementSeq, sharedPool));
            } else {
                out.add(opt);
            }
        }
        return List.copyOf(out);
    }

    /** Deterministic, modest, tier-scaled vanilla replacement (no strong-tech jump). */
    private static Era1Models.RewardChoiceOption balancedReplacement(
            String originalChoiceId, int tierMinScore, int seq, Map<String, Integer> sharedPool) {
        String newId = originalChoiceId + "_supplies" + seq;
        TreeMap<String, Integer> rewards = new TreeMap<>();
        int scale = tierMinScore >= 35 ? 2 : 1;
        rewards.put("IRON_INGOT", 4 * scale);
        rewards.put("COOKED_BEEF", 6 * scale);
        rewards.put("TORCH", 8 * scale);
        if (sharedPool.containsKey("COPPER_INGOT")) {
            rewards.put("COPPER_INGOT", 4 * scale);
        }
        return new Era1Models.RewardChoiceOption(newId, tierMinScore, rewards);
    }

    /** Generates the full attached-TPA Era I manifest from the baseline file. */
    public static Era1Models.Era1Manifest generateFromBaseline(Era1Models.Era1Manifest baseline) {
        List<Era1Models.ChapterDefinition> chapters = new ArrayList<>();
        for (Era1Models.ChapterDefinition ch : baseline.chapters()) {
            chapters.add(new Era1Models.ChapterDefinition(
                    ch.chapterId(), ch.chapterCode(), ch.era(), ch.title(),
                    ch.prerequisites(), ch.stageIds(), ch.goals(),
                    attachToRewardDefinition(ch.rewardDefinition()),
                    ch.modifiesP1OldSignalStationState(), ch.grantsP1DailySuppliesEarly()));
        }
        return new Era1Models.Era1Manifest(
                baseline.seasonId(), baseline.schemaVersion(), "p3-b1-rev3-tpa-attached-37",
                baseline.mode(), baseline.siteRegistry(), chapters);
    }

    // ------------------------------------------------------------------ task-37 schema-2 full-season derivation

    /**
     * Derives the task-37 full-season 16-chapter candidate (schemaVersion 2) from the untouched
     * frozen reference/full-season-candidate.json:
     * - removes every choice option whose rewards contain TPA_COOLDOWN_COUPON;
     * - adds balanced non-TPA vanilla replacement options when a tier would drop below 2 options;
     * - sets tier10AttachedEntitlements = {"TPA_COOLDOWN_COUPON": 9} and
     *   tier35AttachedEntitlements = {"TPA_COOLDOWN_COUPON": 18} on all 16 chapters;
     * - bumps manifestVersion/seasonId so the old frozen manifest & signatures stay untouched.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> deriveFullSeasonRoot(Map<String, Object> baselineRoot) {
        Map<String, Object> root = (Map<String, Object>) FullSeasonJson.deepCopy(baselineRoot);
        root.put("seasonId", "p3_full_season_tpa_attached_37");
        root.put("manifestVersion", "p3-full-rev2-tpa-attached-37");
        root.put("schemaNote", "Task-37 FULL_SEASON_16_CHAPTER_TPA_ATTACHED_REV2 (baseline goals/sites unchanged; TPA choices removed; attached 9/18)");
        List<Object> chapters = (List<Object>) root.get("chapters");
        for (Object chObj : chapters) {
            Map<String, Object> ch = (Map<String, Object>) chObj;
            int chapterId = ((FullSeasonJson.Num) ch.get("chapterId")).value().intValue();
            Map<String, Object> rd = (Map<String, Object>) ch.get("rewardDefinition");
            rd.put("tier10Choices", stripFullSeasonTpaChoices(
                    (List<Object>) rd.get("tier10Choices"), 10, chapterId));
            rd.put("tier35Choices", stripFullSeasonTpaChoices(
                    (List<Object>) rd.get("tier35Choices"), 35, chapterId));
            rd.put("tier10AttachedEntitlements",
                    new java.util.LinkedHashMap<>(Map.of("TPA_COOLDOWN_COUPON", new FullSeasonJson.Num("9"))));
            rd.put("tier35AttachedEntitlements",
                    new java.util.LinkedHashMap<>(Map.of("TPA_COOLDOWN_COUPON", new FullSeasonJson.Num("18"))));
        }
        return root;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> stripFullSeasonTpaChoices(List<Object> choices, int tierMinScore, int chapterId) {
        List<Object> kept = new ArrayList<>();
        int removed = 0;
        for (Object o : choices) {
            Map<String, Object> co = (Map<String, Object>) o;
            Map<String, Object> rewards = (Map<String, Object>) co.get("rewards");
            if (rewards.containsKey("TPA_COOLDOWN_COUPON")) {
                removed++;
                continue;
            }
            kept.add(o);
        }
        if (removed > 0 && kept.size() < 2) {
            // Balance: keep at least 2 non-TPA options per tier without strong-tech jump.
            String suffix = tierMinScore == 35 ? "t35_reserve_supply" : "t10_reserve_supply";
            Map<String, Object> repl = new java.util.LinkedHashMap<>();
            repl.put("choiceId", "c" + chapterId + "_" + suffix);
            repl.put("tierMinScore", new FullSeasonJson.Num(Integer.toString(tierMinScore)));
            Map<String, Object> rw = new java.util.LinkedHashMap<>();
            int scale = tierMinScore == 35 ? 2 : 1;
            rw.put("IRON_INGOT", new FullSeasonJson.Num(Integer.toString(4 * scale)));
            rw.put("COOKED_BEEF", new FullSeasonJson.Num(Integer.toString(6 * scale)));
            rw.put("TORCH", new FullSeasonJson.Num(Integer.toString(8 * scale)));
            repl.put("rewards", rw);
            kept.add(repl);
        }
        return kept;
    }

    /** Verifies (strict load + compile) the derived full-season candidate without touching the baseline. */
    public static FullSeasonModels.CompileResult verifyFullSeasonCandidate(Map<String, Object> root) {
        var manifest = FullSeasonLoader.fromRoot(root);
        return FullSeasonCompiler.compile(manifest);
    }

    /** Writes the candidate JSON strictly, only inside this task's own reference directory. */
    public static Path writeCandidate(Path baselineJson, Path targetPath) throws Exception {
        Era1Models.Era1Manifest baseline = Era1JsonLoader.load(baselineJson);
        Era1Models.Era1Manifest candidate = generateFromBaseline(baseline);
        StringBuilder sb = new StringBuilder(16_384);
        sb.append("{\n");
        sb.append("  \"seasonId\": \"").append(candidate.seasonId()).append("\",\n");
        sb.append("  \"schemaVersion\": ").append(candidate.schemaVersion()).append(",\n");
        sb.append("  \"manifestVersion\": \"").append(candidate.manifestVersion()).append("\",\n");
        sb.append("  \"mode\": \"").append(candidate.mode().name()).append("\",\n");
        sb.append("  \"siteRegistry\": ");
        sb.append(siteRegistryJson(candidate));
        sb.append(",\n");
        sb.append("  \"chapters\": [\n");
        for (int i = 0; i < candidate.chapters().size(); i++) {
            sb.append(chapterJson(candidate.chapters().get(i)));
            sb.append(i + 1 < candidate.chapters().size() ? ",\n" : "\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        Files.createDirectories(targetPath.getParent());
        Files.writeString(targetPath, sb.toString(), StandardCharsets.UTF_8);
        // Self-verify: the written candidate must strictly reload AND compile with zero new structural issues
        Era1Models.Era1Manifest reloaded = Era1JsonLoader.load(targetPath);
        Era1Models.CompiledEra1Bundle compiled = Era1Compiler.compile(reloaded);
        var baselineIssues = Era1Compiler.compile(baseline).report().issues();
        if (compiled.report().issues().size() != baselineIssues.size()) {
            throw new IllegalStateException("candidate compile issue count changed: "
                    + compiled.report().issues().size() + " vs baseline " + baselineIssues.size());
        }
        for (var ch : reloaded.chapters()) {
            var rd = ch.rewardDefinition();
            if (!Integer.valueOf(9).equals(rd.tier10AttachedEntitlements().get("TPA_COOLDOWN_COUPON"))
                    || !Integer.valueOf(18).equals(rd.tier35AttachedEntitlements().get("TPA_COOLDOWN_COUPON"))) {
                throw new IllegalStateException("C" + ch.chapterId() + " attached entitlements wrong");
            }
            for (var opt : rd.tier10Choices()) {
                if (opt.rewards().containsKey("TPA_COOLDOWN_COUPON")) {
                    throw new IllegalStateException("C" + ch.chapterId() + " tier10 still contains TPA choice");
                }
            }
            for (var opt : rd.tier35Choices()) {
                if (opt.rewards().containsKey("TPA_COOLDOWN_COUPON")) {
                    throw new IllegalStateException("C" + ch.chapterId() + " tier35 still contains TPA choice");
                }
            }
        }
        return targetPath;
    }

    private static String siteRegistryJson(Era1Models.Era1Manifest m) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        int i = 0;
        for (var ref : m.siteRegistry().values()) {
            sb.append("    \"").append(ref.refId()).append("\": {\n");
            sb.append("      \"displayName\": \"").append(jsonEsc(ref.displayName())).append("\",\n");
            sb.append("      \"status\": \"").append(ref.status().name()).append("\",\n");
            sb.append("      \"worldName\": ").append(ref.worldName() == null ? "null" : "\"" + ref.worldName() + "\"").append(",\n");
            sb.append("      \"x\": ").append(ref.x() == null ? "null" : ref.x()).append(",\n");
            sb.append("      \"y\": ").append(ref.y() == null ? "null" : ref.y()).append(",\n");
            sb.append("      \"z\": ").append(ref.z() == null ? "null" : ref.z()).append("\n");
            sb.append("    }").append(++i < m.siteRegistry().size() ? ",\n" : "\n");
        }
        sb.append("  }");
        return sb.toString();
    }

    private static String chapterJson(Era1Models.ChapterDefinition ch) {
        StringBuilder sb = new StringBuilder("    {\n");
        sb.append("      \"chapterId\": ").append(ch.chapterId()).append(",\n");
        sb.append("      \"chapterCode\": \"").append(jsonEsc(ch.chapterCode())).append("\",\n");
        sb.append("      \"era\": ").append(ch.era()).append(",\n");
        sb.append("      \"title\": \"").append(jsonEsc(ch.title())).append("\",\n");
        sb.append("      \"prerequisites\": ").append(intArray(ch.prerequisites())).append(",\n");
        sb.append("      \"stageIds\": ").append(strArray(ch.stageIds())).append(",\n");
        sb.append("      \"goals\": ").append(goalsJson(ch)).append(",\n");
        sb.append("      \"rewardDefinition\": ").append(rewardJson(ch.rewardDefinition())).append(",\n");
        sb.append("      \"modifiesP1OldSignalStationState\": ").append(ch.modifiesP1OldSignalStationState()).append(",\n");
        sb.append("      \"grantsP1DailySuppliesEarly\": ").append(ch.grantsP1DailySuppliesEarly()).append("\n");
        sb.append("    }");
        return sb.toString();
    }

    private static String goalsJson(Era1Models.ChapterDefinition ch) {
        StringBuilder sb = new StringBuilder("[\n");
        for (int i = 0; i < ch.goals().size(); i++) {
            sb.append(goalJson(ch.goals().get(i)));
            sb.append(i + 1 < ch.goals().size() ? ",\n" : "\n");
        }
        sb.append("      ]");
        return sb.toString();
    }

    private static String goalJson(Era1Models.GoalMetadata g) {
        StringBuilder sb = new StringBuilder("        {\n");
        sb.append("          \"goalId\": \"").append(jsonEsc(g.goalId())).append("\",\n");
        sb.append("          \"stageIndex\": ").append(g.stageIndex()).append(",\n");
        sb.append("          \"mandatory\": ").append(g.mandatory()).append(",\n");
        sb.append("          \"operationKind\": \"").append(g.operationKind().name()).append("\",\n");
        sb.append("          \"target\": ").append(g.target()).append(",\n");
        sb.append("          \"weightPct\": ").append(g.weightPct()).append(",\n");
        sb.append("          \"parentDisplayGroup\": ").append(jsonNullable(g.parentDisplayGroup())).append(",\n");
        sb.append("          \"itemMaterial\": ").append(jsonNullable(g.itemMaterial())).append(",\n");
        sb.append("          \"blockMaterial\": ").append(jsonNullable(g.blockMaterial())).append(",\n");
        sb.append("          \"facilityComponents\": ").append(intMap(g.facilityComponents())).append(",\n");
        sb.append("          \"siteRefs\": ").append(strArray(g.siteRefs())).append(",\n");
        sb.append("          \"slimefunMachineId\": ").append(jsonNullable(g.slimefunMachineId())).append(",\n");
        sb.append("          \"leaseServiceRef\": ").append(jsonNullable(g.leaseServiceRef())).append(",\n");
        sb.append("          \"mobTagPdc\": ").append(jsonNullable(g.mobTagPdc())).append(",\n");
        sb.append("          \"milestoneEffect\": ").append(jsonNullable(g.milestoneEffect())).append(",\n");
        sb.append("          \"modifiesP1OldSignalStationState\": ")
                .append(g.modifiesP1OldSignalStationState() == null ? "null" : g.modifiesP1OldSignalStationState()).append(",\n");
        sb.append("          \"bonusCondition\": ").append(jsonNullable(g.bonusCondition())).append(",\n");
        sb.append("          \"filters\": ").append(filtersJson(g.filters())).append(",\n");
        sb.append("          \"oneOfTracks\": ").append(tracksJson(g.oneOfTracks())).append(",\n");
        sb.append("          \"ledgerBlockerNote\": ").append(jsonNullable(g.ledgerBlockerNote())).append("\n");
        sb.append("        }");
        return sb.toString();
    }

    private static String filtersJson(Era1Models.GoalFilters f) {
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("            \"requirePlayerDamage\": ").append(f.requirePlayerDamage()).append(",\n");
        sb.append("            \"excludeAutomatedDeath\": ").append(f.excludeAutomatedDeath()).append(",\n");
        sb.append("            \"excludeDefenseEventMobs\": ").append(f.excludeDefenseEventMobs()).append(",\n");
        sb.append("            \"requireManagedZombie\": ").append(f.requireManagedZombie()).append(",\n");
        sb.append("            \"excludeTurnedZombie\": ").append(f.excludeTurnedZombie()).append(",\n");
        sb.append("            \"requireSpecificVariant\": ").append(f.requireSpecificVariant()).append(",\n");
        sb.append("            \"preferredVariants\": ").append(strArray(f.preferredVariants())).append(",\n");
        sb.append("            \"requireBloodMoonWait\": ").append(f.requireBloodMoonWait()).append(",\n");
        sb.append("            \"requireFullGrowthAge\": ").append(f.requireFullGrowthAge()).append(",\n");
        sb.append("            \"disallowCoordCouponShortcut\": ").append(f.disallowCoordCouponShortcut()).append(",\n");
        sb.append("            \"verifyAllAtomicReadOnly\": ").append(f.verifyAllAtomicReadOnly()).append(",\n");
        sb.append("            \"allowExistingFacilityVerify\": ").append(f.allowExistingFacilityVerify()).append(",\n");
        sb.append("            \"allowPublicOrOwnLegitCamp\": ").append(f.allowPublicOrOwnLegitCamp()).append(",\n");
        sb.append("            \"decoupledFromP1Restored\": ").append(f.decoupledFromP1Restored()).append(",\n");
        sb.append("            \"noGuessedPersonalOwner\": ").append(f.noGuessedPersonalOwner()).append(",\n");
        sb.append("            \"blockedByDailyStationCd\": ").append(f.blockedByDailyStationCd()).append(",\n");
        sb.append("            \"stackDailyRewardPool\": ").append(f.stackDailyRewardPool()).append(",\n");
        sb.append("            \"medicines\": ").append(strArray(f.medicines())).append("\n");
        sb.append("          }");
        return sb.toString();
    }

    private static String tracksJson(List<Era1Models.OneOfTrack> tracks) {
        if (tracks.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[\n");
        for (int i = 0; i < tracks.size(); i++) {
            Era1Models.OneOfTrack t = tracks.get(i);
            sb.append("            {\n");
            sb.append("              \"trackId\": \"").append(jsonEsc(t.trackId())).append("\",\n");
            sb.append("              \"operationKind\": \"").append(t.operationKind().name()).append("\",\n");
            sb.append("              \"creditPerEvent\": ").append(t.creditPerEvent()).append(",\n");
            sb.append("              \"maxEvents\": ").append(t.maxEvents()).append(",\n");
            sb.append("              \"maxWeightPoints\": ").append(t.maxWeightPoints()).append(",\n");
            sb.append("              \"filters\": ").append(filtersJson(t.filters())).append("\n");
            sb.append("            }").append(i + 1 < tracks.size() ? ",\n" : "\n");
        }
        sb.append("          ]");
        return sb.toString();
    }

    private static String rewardJson(Era1Models.ChapterRewardDefinition rd) {
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("        \"sharedPool\": ").append(intMap(rd.sharedPool())).append(",\n");
        sb.append("        \"tier10Choices\": ").append(choicesJson(rd.tier10Choices())).append(",\n");
        sb.append("        \"tier35Choices\": ").append(choicesJson(rd.tier35Choices())).append(",\n");
        sb.append("        \"guaranteedMementoId\": \"").append(jsonEsc(rd.guaranteedMementoId())).append("\",\n");
        sb.append("        \"guaranteedMementoLabel\": \"").append(jsonEsc(rd.guaranteedMementoLabel())).append("\",\n");
        if (rd.eraRankCoordCouponPolicy() == null) {
            sb.append("        \"eraRankCoordCouponPolicy\": null,\n");
        } else {
            var p = rd.eraRankCoordCouponPolicy();
            sb.append("        \"eraRankCoordCouponPolicy\": {\"rank1\": ").append(p.rank1())
                    .append(", \"rank2\": ").append(p.rank2())
                    .append(", \"rank3\": ").append(p.rank3())
                    .append(", \"fillEmptyRanks\": ").append(p.fillEmptyRanks()).append("},\n");
        }
        sb.append("        \"oneTierChoiceOnly\": ").append(rd.oneTierChoiceOnly()).append(",\n");
        sb.append("        \"noCouponHoldingCap\": ").append(rd.noCouponHoldingCap()).append(",\n");
        sb.append("        \"landRewardsPending12\": ").append(rd.landRewardsPending12()).append(",\n");
        sb.append("        \"tier10AttachedEntitlements\": ").append(intMap(rd.tier10AttachedEntitlements())).append(",\n");
        sb.append("        \"tier35AttachedEntitlements\": ").append(intMap(rd.tier35AttachedEntitlements())).append("\n");
        sb.append("      }");
        return sb.toString();
    }

    private static String choicesJson(List<Era1Models.RewardChoiceOption> list) {
        if (list.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[\n");
        for (int i = 0; i < list.size(); i++) {
            Era1Models.RewardChoiceOption c = list.get(i);
            sb.append("          {\"choiceId\": \"").append(jsonEsc(c.choiceId()))
                    .append("\", \"tierMinScore\": ").append(c.tierMinScore())
                    .append(", \"rewards\": ").append(intMap(c.rewards()))
                    .append("}").append(i + 1 < list.size() ? ",\n" : "\n");
        }
        sb.append("        ]");
        return sb.toString();
    }

    private static String intMap(Map<String, Integer> m) {
        if (m.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder("{");
        int i = 0;
        for (var e : new TreeMap<>(m).entrySet()) {
            if (i++ > 0) sb.append(", ");
            sb.append('"').append(e.getKey()).append("\": ").append(e.getValue());
        }
        return sb.append('}').toString();
    }

    private static String intArray(List<Integer> list) {
        if (list.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        return sb.append(']').toString();
    }

    private static String strArray(List<String> list) {
        if (list.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append('"').append(jsonEsc(list.get(i))).append('"');
        }
        return sb.append(']').toString();
    }

    private static String jsonNullable(String s) {
        return s == null ? "null" : "\"" + jsonEsc(s) + "\"";
    }

    /**
     * Derives + writes + self-verifies the schema-2 16-chapter candidate at targetPath.
     * The baseline file is only read (strict parse), never modified.
     */
    public static Path writeFullSeasonCandidate(Path baselineJson, Path targetPath) throws Exception {
        Map<String, Object> baselineRoot = FullSeasonJson.readObjectFile(baselineJson);
        Map<String, Object> derivedRoot = deriveFullSeasonRoot(baselineRoot);
        var result = verifyFullSeasonCandidate(derivedRoot);
        if (!result.structuralDefects().isEmpty()) {
            throw new IllegalStateException("derived full-season candidate has structural defects: " + result.structuralDefects());
        }
        if (result.hasBlockerCode("INVALID_ATTACHED_ENTITLEMENTS")) {
            throw new IllegalStateException("derived full-season candidate failed attached entitlement validation: " + result.blockers());
        }
        if (result.chapters().size() != 16) {
            throw new IllegalStateException("derived full-season candidate must contain 16 chapters, got " + result.chapters().size());
        }
        for (var ch : result.manifest().chapters()) {
            for (var g : ch.goals()) {
                if (g.goalId().contains("reserve_supply")) {
                    throw new IllegalStateException("unexpected goal collision: " + g.goalId());
                }
            }
        }
        String json = FullSeasonJson.canonicalize(derivedRoot) + "\n";
        Files.createDirectories(targetPath.getParent());
        Files.writeString(targetPath, json, StandardCharsets.UTF_8);
        // Strict reload from disk must reproduce identical signatures (deterministic, byte-stable).
        var reloaded = FullSeasonCompiler.compile(FullSeasonLoader.load(targetPath));
        if (!reloaded.manifestSignature().equals(result.manifestSignature())
                || !reloaded.chapterSignatures().equals(result.chapterSignatures())) {
            throw new IllegalStateException("derived full-season candidate is not stable across reload");
        }
        return targetPath;
    }

    /**
     * Standalone generator entry point (pure offline; run by build/test harness or Root):
     * args: baselineEra1Json targetEra1Json baselineFullSeasonJson targetFullSeasonJson
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            throw new IllegalArgumentException("usage: Season37AttachedTpaDataGenerator <baseline-era1.json> <target-era1.json> <baseline-full.json> <target-full.json>");
        }
        writeCandidate(Path.of(args[0]), Path.of(args[1]));
        writeFullSeasonCandidate(Path.of(args[2]), Path.of(args[3]));
        System.out.println("TASK37_ATTACHED_TPA_DATA_GENERATED era1=" + args[1] + " fullSeason=" + args[3]);
    }

    private static String jsonEsc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
