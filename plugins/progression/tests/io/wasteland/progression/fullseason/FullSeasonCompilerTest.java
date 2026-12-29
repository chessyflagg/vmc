package io.wasteland.progression.fullseason;

import io.wasteland.progression.fullseason.FullSeasonJson.JsonException;
import io.wasteland.progression.fullseason.FullSeasonModels;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
import io.wasteland.progression.fullseason.FullSeasonModels.CompileResult;
import io.wasteland.progression.fullseason.FullSeasonModels.SiteStatus;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Pure offline test suite for the generic 16-chapter full-season compiler layer (task 32).
 *
 * Usage: FullSeasonCompilerTest &lt;reference/full-season-candidate.json&gt; [&lt;unusedTmpDir&gt;]
 *
 * Covers: strict schema-2 loading, 1..16 / era / weight / uniqueness invariants, same-stage dependency and
 * lease-mutex acyclicity, site disclosure / authorization gates, normalized reward ids, deterministic frozen
 * signatures over ALL semantic fields, fail-closed unknown operators / fields, and the "compiled but BLOCKED"
 * classification of the 8 pending-native operator kinds (17 goal references).
 *
 * No shell, no network, no ledger, no live server, no player data.
 */
public final class FullSeasonCompilerTest {
    private static int pass = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        pass++;
    }

    private static void expectThrows(Class<? extends Throwable> expected, Runnable r, String msg) {
        try {
            r.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                pass++;
                return;
            }
            throw new AssertionError("FAIL(" + msg + "): expected " + expected.getSimpleName() + " got " + t, t);
        }
        throw new AssertionError("FAIL(" + msg + "): expected " + expected.getSimpleName() + " but nothing thrown");
    }

    // ------------------------------------------------------------------ tree helpers

    @SuppressWarnings("unchecked")
    private static Map<String, Object> chapter(Map<String, Object> root, int chapterId) {
        return (Map<String, Object>) ((List<Object>) root.get("chapters")).get(chapterId - 1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> goal(Map<String, Object> root, int chapterId, String goalId) {
        for (Object o : (List<Object>) chapter(root, chapterId).get("goals")) {
            Map<String, Object> g = (Map<String, Object>) o;
            if (goalId.equals(g.get("goalId"))) return g;
        }
        throw new AssertionError("goal not found: " + goalId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> site(Map<String, Object> root, String refId) {
        return (Map<String, Object>) ((Map<String, Object>) root.get("siteRegistry")).get(refId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> rewardDef(Map<String, Object> root, int chapterId) {
        return (Map<String, Object>) chapter(root, chapterId).get("rewardDefinition");
    }

    private static CompileResult compileMutated(Map<String, Object> base, Consumer<Map<String, Object>> mutation) {
        @SuppressWarnings("unchecked")
        Map<String, Object> copy = (Map<String, Object>) FullSeasonJson.deepCopy(base);
        mutation.accept(copy);
        return FullSeasonCompiler.compile(FullSeasonLoader.fromRoot(copy));
    }

    private static void expectBlocker(String desc, CompileResult r, String code) {
        if (!r.hasBlockerCode(code)) {
            throw new AssertionError("FAIL: " + desc + " -> expected blocker " + code + " but got issues=" + r.issues());
        }
        pass++;
    }

    private static void expectNoBlocker(String desc, CompileResult r, String code) {
        if (r.hasBlockerCode(code)) {
            throw new AssertionError("FAIL: " + desc + " -> unexpected blocker " + code);
        }
        pass++;
    }

    private static void expectStructuralDefect(String desc, CompileResult r) {
        if (r.structuralDefects().isEmpty()) {
            throw new AssertionError("FAIL: " + desc + " -> expected at least one structural defect");
        }
        pass++;
    }

    private static FullSeasonJson.Num num(int v) {
        return new FullSeasonJson.Num(Integer.toString(v));
    }

    // ------------------------------------------------------------------ suite

    public static void main(String[] args) {
        if (args.length < 1) {
            throw new IllegalArgumentException("usage: FullSeasonCompilerTest <full-season-candidate.json> [tmpDir]");
        }
        Path reference = Path.of(args[0]);
        FullSeasonManifest manifest = FullSeasonLoader.load(reference);
        Map<String, Object> root = manifest.root();

        // ---- 1. strict load + reference shape ----
        check(manifest.schemaVersion() == 2, "schemaVersion == 2");
        check(manifest.chapters().size() == 16, "exactly 16 chapters");
        check(manifest.siteRegistry().size() == 22, "22 normalized sites, got " + manifest.siteRegistry().size());
        long tbd = manifest.siteRegistry().values().stream().filter(s -> s.status() == SiteStatus.TBD_FIELD_SURVEY).count();
        long unauth = manifest.siteRegistry().values().stream().filter(s -> s.status() == SiteStatus.CANDIDATE_NOT_AUTHORIZED).count();
        check(tbd == 12, "12 TBD_FIELD_SURVEY sites, got " + tbd);
        check(unauth == 4, "4 CANDIDATE_NOT_AUTHORIZED sites, got " + unauth);
        check(manifest.rewardCatalog().containsKey("EXTRA_LAND_CHUNK"), "normalized EXTRA_LAND_CHUNK present");
        check(manifest.rewardCatalog().containsKey("EXTRA_WARP_SLOT"), "normalized EXTRA_WARP_SLOT present");
        check(manifest.rewardCatalog().containsKey("TECH_BOX_ERA2"), "normalized TECH_BOX_ERA2 present");
        for (String alias : FullSeasonLoader.DEPRECATED_REWARD_ALIASES) {
            check(!manifest.rewardCatalog().containsKey(alias), "deprecated alias absent: " + alias);
        }
        int topLevelGoals = manifest.chapters().stream().mapToInt(c -> c.goals().size()).sum();
        int tracks = manifest.chapters().stream().mapToInt(c -> c.goals().stream().mapToInt(g -> g.oneOfTracks().size()).sum()).sum();
        check(topLevelGoals == 176, "176 top-level goals, got " + topLevelGoals);
        check(tracks == 8, "8 one-of tracks, got " + tracks);
        check(!manifest.activationAllowedFlag(), "reference activationAllowed flag is false");

        // ---- 2. compile: data compiles, pending-native is BLOCKED, activation never granted ----
        CompileResult result = FullSeasonCompiler.compile(manifest);
        if (!result.structuralDefects().isEmpty()) {
            throw new AssertionError("FAIL: reference candidate has structural defects: " + result.structuralDefects());
        }
        pass++;
        check(result.chapters().size() == 16, "all 16 chapters compiled");
        check(result.pendingNativeOperatorKinds().size() == 8,
                "8 pending-native operator kinds, got " + result.pendingNativeOperatorKinds());
        check(result.pendingNativeGoals().size() == 17,
                "17 pending-native goal references, got " + result.pendingNativeGoals().size());
        check(result.pendingNativeOperatorKinds().equals(FullSeasonModels.OperationKind.pendingNativeKindNames()),
                "pending kinds == all non-native-ready OperationKinds");
        check(!result.activationAllowed(), "activationAllowed is constant false");
        for (int c = 1; c <= 16; c++) {
            String sig = result.chapter(c).contentSignature();
            check(sig.matches("[0-9a-f]{64}"), "C" + c + " signature is sha256 hex");
            check(result.chapter(c).structuralDefectFree(), "C" + c + " free of structural defects");
        }
        check(result.chapter(16).pendingNativeGoalIds().size() == 1, "C16 has exactly 1 pending-native goal (boss phase)");
        check(result.chapter(16).pendingNativeGoalIds().contains("c16_dawn_boss_phase"), "C16 boss phase is BLOCKED pending native");
        check(result.hasBlockerCode("PENDING_NATIVE_OPERATOR"), "PENDING_NATIVE_OPERATOR reported");
        check(result.hasBlockerCode("UNRESOLVED_SITE_REF"), "UNRESOLVED_SITE_REF reported for TBD sites");
        check(result.hasBlockerCode("UNAUTHORIZED_SITE_REF"), "UNAUTHORIZED_SITE_REF reported for candidate sites");
        check(result.hasBlockerCode("NATIVE_IMPL_PENDING"), "NATIVE_IMPL_PENDING reported for NETWORK_IO / ENERGY_GRID");

        // signature format + canonical round trip
        check(result.manifestSignature().matches("[0-9a-f]{64}"), "manifest signature is sha256 hex");
        String c1Canonical = result.chapter(1).canonicalChapterJson();
        check(FullSeasonJson.canonicalize(FullSeasonJson.parseObject(c1Canonical, "c1")).equals(c1Canonical),
                "canonical chapter JSON re-canonicalizes to identical text");
        check(FullSeasonJson.sha256Hex(c1Canonical).equals(result.chapter(1).contentSignature()),
                "contentSignature == sha256(canonicalChapterJson)");

        // ---- 3. deterministic signatures ----
        CompileResult again = FullSeasonCompiler.compile(FullSeasonLoader.parse(FullSeasonJson.canonicalize(root), "canonical"));
        check(again.manifestSignature().equals(result.manifestSignature()), "manifest signature stable across key order / whitespace");
        check(again.chapterSignatures().equals(result.chapterSignatures()), "chapter signatures stable across key order / whitespace");

        @SuppressWarnings("unchecked")
        CompileResult reordered = compileMutated(root, r -> {
            List<Object> chs = new ArrayList<>((List<Object>) r.get("chapters"));
            java.util.Collections.reverse(chs);
            r.put("chapters", chs);
        });
        check(reordered.hasBlockerCode("NON_SEQUENTIAL_CHAPTER_ID"), "reordered chapters flagged");
        for (int c = 1; c <= 16; c++) {
            String a = result.chapterSignatures().get("C" + c);
            String b = reordered.chapterSignatures().get("C" + c);
            check(a.equals(b), "C" + c + " signature independent of chapter array position");
        }

        // ---- 4. every semantic field participates in the frozen signature ----
        CompileResult noteChanged = compileMutated(root, r -> goal(r, 5, "c5_opt_solar_panel_verify").put("note", "changed note"));
        check(!noteChanged.chapter(5).contentSignature().equals(result.chapter(5).contentSignature()),
                "goal note participates in C5 signature");
        check(noteChanged.chapter(6).contentSignature().equals(result.chapter(6).contentSignature()),
                "unrelated chapter signature unchanged");

        CompileResult provChanged = compileMutated(root, r -> site(r, "npc_signal_terminal").put("provenance", "changed"));
        check(!provChanged.chapter(6).contentSignature().equals(result.chapter(6).contentSignature()),
                "site provenance participates in signature of referencing chapter");
        check(provChanged.chapter(1).contentSignature().equals(result.chapter(1).contentSignature()),
                "chapter without that site keeps signature");

        CompileResult gateChanged = compileMutated(root, r -> goal(r, 6, "c6_visit_hub_terminal").put("hideBeforeDiscovery", false));
        check(!gateChanged.chapter(6).contentSignature().equals(result.chapter(6).contentSignature()),
                "hideBeforeDiscovery participates in signature");
        expectBlocker("C6 gate without hiding", gateChanged, "DISCLOSURE_GATE_INCONSISTENT");

        CompileResult policyChanged = compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) r.get("policyRefs");
            p.put("eraTop3CoordCouponPolicy", "tampered");
        });
        check(!policyChanged.chapter(1).contentSignature().equals(result.chapter(1).contentSignature()),
                "policyRefs participate in every chapter signature");
        expectBlocker("era top3 policy text tampered", policyChanged, "ERA_TOP3_POLICY_MISMATCH");

        CompileResult trackChanged = compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> track = (Map<String, Object>) ((List<Object>) goal(r, 7, "c7_joint_rescue_group").get("oneOfTracks")).get(0);
            track.put("noSelfHarm", false);
        });
        check(!trackChanged.chapter(7).contentSignature().equals(result.chapter(7).contentSignature()),
                "track filter participates in signature");
        expectBlocker("medical track self harm", trackChanged, "SELF_HARM_TRACK");

        CompileResult catalogChanged = compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> cat = (Map<String, Object>) r.get("typedRewardCatalog");
            @SuppressWarnings("unchecked")
            Map<String, Object> extra = (Map<String, Object>) cat.get("EXTRA_LAND_CHUNK");
            extra.put("cap", num(15));
        });
        check(!catalogChanged.chapter(3).contentSignature().equals(result.chapter(3).contentSignature()),
                "typed reward catalog participates in signature");

        CompileResult filterChanged = compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> filters = (Map<String, Object>) goal(r, 1, "c1_patrol_clear").get("filters");
            filters.put("requireManagedZombie", true);
        });
        check(!filterChanged.chapter(1).contentSignature().equals(result.chapter(1).contentSignature()),
                "verbose filters participate in signature");

        // ---- 5. fail closed: unknown operators / fields / aliases / malformed JSON ----
        expectThrows(JsonException.class, () -> compileMutated(root, r -> goal(r, 1, "c1_npc_brief").put("operationKind", "TELEPORT_TO_BOSS")),
                "unknown operator kind rejected");
        expectThrows(JsonException.class, () -> compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> track = (Map<String, Object>) ((List<Object>) goal(r, 3, "c3_rescue_group").get("oneOfTracks")).get(0);
            track.put("operationKind", "WARP_ANYWHERE");
        }), "unknown track operator rejected");
        expectThrows(JsonException.class, () -> compileMutated(root, r -> r.put("fifthEra", true)), "unknown root key rejected");
        expectThrows(JsonException.class, () -> compileMutated(root, r -> goal(r, 1, "c1_npc_brief").put("teleportAllowed", true)),
                "unknown goal key rejected");
        expectThrows(JsonException.class, () -> compileMutated(root, r -> chapter(r, 1).put("mapReset", true)),
                "unknown chapter key rejected");
        expectThrows(JsonException.class, () -> compileMutated(root, r -> site(r, "npc_survivor_liaison").put("biome", "plains")),
                "unknown site key rejected");
        expectThrows(JsonException.class, () -> compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> rd = rewardDef(r, 1);
            @SuppressWarnings("unchecked")
            Map<String, Object> choice = (Map<String, Object>) ((List<Object>) rd.get("tier10Choices")).get(0);
            @SuppressWarnings("unchecked")
            Map<String, Object> rewards = (Map<String, Object>) choice.get("rewards");
            rewards.put("LAND_EXTRA_CHUNK", num(1));
        }), "deprecated reward alias rejected");
        expectThrows(JsonException.class, () -> FullSeasonLoader.parse("{\"a\":1,\"a\":2}", "dup"), "duplicate JSON key rejected");
        expectThrows(JsonException.class, () -> FullSeasonLoader.parse("{\"schemaVersion\":2} {}", "trailing"), "trailing JSON rejected");
        expectThrows(JsonException.class, () -> FullSeasonLoader.parse("{\"a\": /*comment*/ 1}", "comment"), "JSON comment rejected (Strictness.STRICT)");
        expectThrows(JsonException.class, () -> FullSeasonLoader.parse("{\"a\": NaN}", "nan"), "NaN rejected (Strictness.STRICT)");
        expectThrows(JsonException.class, () -> FullSeasonLoader.parse("{'a': 1}", "singleQuote"), "single quotes rejected (Strictness.STRICT)");
        expectThrows(JsonException.class, () -> compileMutated(root, r -> r.put("schemaVersion", num(1))), "schemaVersion 1 rejected");
        expectThrows(JsonException.class, () -> compileMutated(root, r -> r.put("worldName", "world")), "foreign world rejected");
        expectThrows(JsonException.class, () -> compileMutated(root, r -> site(r, "npc_survivor_liaison").put("status", "GUESSED")),
                "unknown site status rejected");
        expectThrows(JsonException.class, () -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> copy = (Map<String, Object>) FullSeasonJson.deepCopy(root);
            @SuppressWarnings("unchecked")
            Map<String, Object> cat = (Map<String, Object>) copy.get("typedRewardCatalog");
            cat.put("LAND_EXTRA_WARP_SLOT", new TreeMap<String, Object>());
            FullSeasonLoader.fromRoot(copy);
        }, "deprecated alias as catalog entry rejected");

        // ---- 6. structural mutations -> specific blockers ----
        expectBlocker("activation flag", compileMutated(root, r -> r.put("activationAllowed", true)), "ACTIVATION_FORBIDDEN");
        expectBlocker("fifth era", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) r.get("policyRefs");
            p.put("noFifthEra", false);
        }), "FIFTH_ERA_OR_DIFFICULTY_FORBIDDEN");
        expectBlocker("two leases", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) r.get("policyRefs");
            p.put("maxConcurrentActivityLeases", num(2));
        }), "GLOBAL_LEASE_POLICY_VIOLATION");
        expectBlocker("tpa cap", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) r.get("policyRefs");
            p.put("tpaCooldownCouponHoldingCap", num(3));
        }), "TPA_COUPON_CAP_VIOLATION");
        expectBlocker("native warp changed", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) r.get("policyRefs");
            p.put("nativeWarpUnchanged1219", false);
        }), "NATIVE_WARP_POLICY_VIOLATION");
        expectBlocker("map reset", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) r.get("policyRefs");
            p.put("noResourceWorldOrMapResetInP3", false);
        }), "MAP_RESET_POLICY_VIOLATION");
        expectBlocker("15 chapters", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            List<Object> chs = new ArrayList<>((List<Object>) r.get("chapters"));
            chs.remove(15);
            r.put("chapters", chs);
        }), "INVALID_CHAPTER_COUNT");
        expectBlocker("wrong era", compileMutated(root, r -> chapter(r, 3).put("era", num(1))), "INVALID_ERA");
        expectBlocker("skipped prerequisite", compileMutated(root, r -> chapter(r, 5).put("prerequisites", List.of(num(3)))), "INVALID_PREREQS");
        expectBlocker("five stages", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            List<Object> stages = new ArrayList<>((List<Object>) chapter(r, 1).get("stageIds"));
            stages.add("c1_s4_extra"); stages.add("c1_s5_extra");
            chapter(r, 1).put("stageIds", stages);
        }), "INVALID_STAGE_COUNT");
        expectBlocker("weight 99", compileMutated(root, r -> goal(r, 1, "c1_npc_brief").put("weightPct", num(14))), "WEIGHT_SUM_NOT_100");
        expectBlocker("optional weight", compileMutated(root, r -> goal(r, 1, "c1_opt_east_camp_visit").put("weightPct", num(5))),
                "INVALID_OPTIONAL_WEIGHT");
        expectBlocker("mandatory weight 0", compileMutated(root, r -> goal(r, 1, "c1_npc_brief").put("weightPct", num(0))),
                "INVALID_MANDATORY_WEIGHT");
        expectBlocker("duplicate goal id", compileMutated(root, r -> goal(r, 2, "c2_npc_order").put("goalId", "c1_npc_brief")),
                "DUPLICATE_GOAL_ID");
        expectBlocker("duplicate track id", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> track = (Map<String, Object>) ((List<Object>) goal(r, 7, "c7_joint_rescue_group").get("oneOfTracks")).get(0);
            track.put("trackId", "c3_track_a_medical");
        }), "DUPLICATE_GOAL_ID");
        expectBlocker("target 0", compileMutated(root, r -> goal(r, 1, "c1_deliver_torches").put("target", num(0))), "INVALID_TARGET");
        expectBlocker("stage index out of range", compileMutated(root, r -> goal(r, 1, "c1_npc_brief").put("stageIndex", num(4))),
                "INVALID_STAGE_INDEX");
        expectBlocker("empty mandatory stage", compileMutated(root, r -> goal(r, 1, "c1_npc_brief").put("stageIndex", num(2))),
                "EMPTY_MANDATORY_STAGE");
        expectBlocker("duplicate milestone", compileMutated(root, r -> goal(r, 16, "c16_npc_brief").put("milestoneEffect", "ERA4_DAWN_PLAN_COMPLETE")),
                "DUPLICATE_MILESTONE_EFFECT");

        // dependencies / lease ordering
        expectBlocker("missing dependency", compileMutated(root, r -> goal(r, 16, "c16_dawn_boss_phase")
                .put("requiresCompletedGoalIds", List.of("c16_does_not_exist"))), "MISSING_DEPENDENCY");
        expectBlocker("self dependency", compileMutated(root, r -> goal(r, 16, "c16_dawn_boss_phase")
                .put("requiresCompletedGoalIds", List.of("c16_dawn_boss_phase"))), "SELF_DEPENDENCY");
        expectBlocker("cross chapter dependency", compileMutated(root, r -> goal(r, 16, "c16_dawn_boss_phase")
                .put("requiresCompletedGoalIds", List.of("c15_npc_brief"))), "CROSS_CHAPTER_DEPENDENCY");
        expectBlocker("later stage prerequisite", compileMutated(root, r -> goal(r, 16, "c16_dawn_defense_phase")
                .put("requiresCompletedGoalIds", List.of("c16_dawn_monument_inscribe"))), "STAGE_ORDER_VIOLATION");
        expectBlocker("dependency cycle", compileMutated(root, r -> {
            goal(r, 16, "c16_dawn_defense_phase").put("requiresCompletedGoalIds", List.of("c16_dawn_boss_phase"));
            goal(r, 16, "c16_dawn_defense_phase").put("forbidSimultaneousLeaseWith", List.of("c16_dawn_boss_phase"));
        }), "DEPENDENCY_CYCLE");
        expectBlocker("mutex without ordering", compileMutated(root, r -> goal(r, 16, "c16_dawn_boss_phase")
                .put("requiresCompletedGoalIds", List.of())), "LEASE_MUTEX_WITHOUT_ORDERING");
        check(!compileMutated(root, r -> goal(r, 16, "c16_dawn_boss_phase").put("requiresCompletedGoalIds", List.of()))
                .chapter(16).structuralDefectFree(), "dependency defect marks C16 structurally defective");
        check(!compileMutated(root, r -> chapter(r, 15).put("seasonFinalePolicy", chapter(r, 16).get("seasonFinalePolicy")))
                .chapter(15).structuralDefectFree(), "chapter-policy defect marks C15 structurally defective");
        check(compileMutated(root, r -> goal(r, 16, "c16_dawn_boss_phase").put("note", "still pending native"))
                .chapter(16).structuralDefectFree(), "expected pending-native blockers alone do not count as structural defects");
        expectBlocker("release without ordered successor", compileMutated(root, r -> goal(r, 16, "c16_dawn_boss_phase")
                .put("requiresCompletedGoalIds", List.of())), "LEASE_RELEASE_WITHOUT_ORDERED_SUCCESSOR");
        expectBlocker("release without successor", compileMutated(root, r -> goal(r, 13, "c13_grid_crisis_drill")
                .put("releasesLeaseBeforeNextGoal", true)), "LEASE_RELEASE_WITHOUT_SUCCESSOR");
        expectBlocker("release without lease", compileMutated(root, r -> goal(r, 1, "c1_npc_debrief")
                .put("releasesLeaseBeforeNextGoal", true)), "LEASE_RELEASE_WITHOUT_LEASE");
        expectBlocker("mutex without lease", compileMutated(root, r -> goal(r, 1, "c1_npc_debrief")
                .put("forbidSimultaneousLeaseWith", List.of("c1_patrol_clear"))), "LEASE_MUTEX_WITHOUT_LEASE");
        expectBlocker("mutex target missing", compileMutated(root, r -> goal(r, 16, "c16_dawn_boss_phase")
                .put("forbidSimultaneousLeaseWith", List.of("c16_ghost"))), "MISSING_LEASE_MUTEX_TARGET");
        expectBlocker("mandatory depends on optional", compileMutated(root, r -> {
            goal(r, 16, "c16_dawn_boss_phase").put("requiresCompletedGoalIds", List.of("c16_opt_zero_beacon_damage"));
            goal(r, 16, "c16_dawn_boss_phase").put("forbidSimultaneousLeaseWith", List.of("c16_opt_zero_beacon_damage"));
        }), "MANDATORY_DEPENDS_ON_OPTIONAL");

        // sites & gates
        expectBlocker("invented coords", compileMutated(root, r -> site(r, "TBD_FIELD_SURVEY_MEDIC_NPC").put("x", num(1))),
                "INVENTED_SITE_COORDINATES");
        expectBlocker("TBD not hidden", compileMutated(root, r -> site(r, "TBD_FIELD_SURVEY_MEDIC_NPC").put("hideBeforeDiscovery", false)),
                "TBD_SITE_NOT_HIDDEN");
        expectBlocker("TBD without unlock", compileMutated(root, r -> site(r, "TBD_FIELD_SURVEY_MEDIC_NPC").put("unlockChapterId", null)),
                "TBD_SITE_MISSING_UNLOCK");
        expectBlocker("resolved site wrong world", compileMutated(root, r -> site(r, "npc_survivor_liaison").put("worldName", "world")),
                "INCOMPLETE_SITE_COORDS");
        expectBlocker("resolved site missing coords", compileMutated(root, r -> site(r, "npc_survivor_liaison").put("y", null)),
                "INCOMPLETE_SITE_COORDS");
        expectBlocker("site unlocks later than referencing chapter", compileMutated(root, r -> site(r, "TBD_FIELD_SURVEY_MEDIC_NPC")
                .put("unlockChapterId", num(8))), "SITE_DISCLOSURE_VIOLATION");
        expectBlocker("unknown site ref", compileMutated(root, r -> goal(r, 1, "c1_npc_brief").put("siteRefs", List.of("npc_ghost"))),
                "UNKNOWN_SITE_REF");
        expectBlocker("duplicate site ref", compileMutated(root, r -> goal(r, 1, "c1_npc_brief")
                .put("siteRefs", List.of("npc_survivor_liaison", "npc_survivor_liaison"))), "DUPLICATE_SITE_REF");
        expectBlocker("gate before C4", compileMutated(root, r -> {
            goal(r, 1, "c1_npc_brief").put("siteDisclosureGate", "REQUIRE_PUBLIC_OR_C4_UNLOCKED");
            goal(r, 1, "c1_npc_brief").put("hideBeforeDiscovery", true);
        }), "DISCLOSURE_GATE_INCONSISTENT");
        expectBlocker("unknown gate", compileMutated(root, r -> goal(r, 6, "c6_visit_hub_terminal").put("siteDisclosureGate", "OPEN_ALL")),
                "UNKNOWN_DISCLOSURE_GATE");

        // rewards
        expectBlocker("non-vanilla shared pool", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> pool = (Map<String, Object>) rewardDef(r, 1).get("sharedPool");
            pool.put("EXTRA_LAND_CHUNK", num(1));
        }), "NON_VANILLA_IN_SHARED_POOL");
        expectBlocker("bad memento", compileMutated(root, r -> rewardDef(r, 1).put("guaranteedMementoId", "TPA_COOLDOWN_COUPON")),
                "UNKNOWN_MEMENTO_ID");
        expectBlocker("wrong tier score", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> choice = (Map<String, Object>) ((List<Object>) rewardDef(r, 1).get("tier10Choices")).get(0);
            choice.put("tierMinScore", num(35));
        }), "INVALID_CHOICE_MIN_SCORE");
        expectBlocker("choice repeats memento", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> choice = (Map<String, Object>) ((List<Object>) rewardDef(r, 1).get("tier35Choices")).get(0);
            @SuppressWarnings("unchecked")
            Map<String, Object> rewards = (Map<String, Object>) choice.get("rewards");
            rewards.put("MEMENTO_CAMP_BANNER", num(1));
        }), "DUPLICATE_GUARANTEED_MEMENTO_IN_CHOICE");
        expectBlocker("unknown reward key", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> choice = (Map<String, Object>) ((List<Object>) rewardDef(r, 1).get("tier10Choices")).get(0);
            @SuppressWarnings("unchecked")
            Map<String, Object> rewards = (Map<String, Object>) choice.get("rewards");
            rewards.put("FREE_LAND", num(1));
        }), "UNKNOWN_REWARD_KEY");
        expectBlocker("duplicate choice id", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> choice = (Map<String, Object>) ((List<Object>) rewardDef(r, 2).get("tier10Choices")).get(0);
            choice.put("choiceId", "c1_t10_tpa");
        }), "DUPLICATE_CHOICE_ID");
        expectBlocker("two tiers allowed", compileMutated(root, r -> rewardDef(r, 1).put("oneTierChoiceOnly", false)),
                "INVALID_CHOICE_POLICY");
        expectBlocker("coupon cap", compileMutated(root, r -> rewardDef(r, 1).put("noCouponHoldingCap", false)),
                "INVALID_COUPON_POLICY");
        expectBlocker("rank pool on non-era-end", compileMutated(root, r -> rewardDef(r, 5).put("eraRankCoordCouponPolicy",
                new TreeMap<>(Map.of("rank1", num(3), "rank2", num(1), "rank3", num(1), "fillEmptyRanks", false)))),
                "UNEXPECTED_ERA_RANK_POOL");
        expectBlocker("rank pool wrong split", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> rp = (Map<String, Object>) rewardDef(r, 8).get("eraRankCoordCouponPolicy");
            rp.put("rank2", num(2));
        }), "INVALID_ERA_RANK_POOL");

        // operator semantics
        expectBlocker("deliver without material", compileMutated(root, r -> goal(r, 5, "c5_deliver_iron_ingot").put("itemMaterial", null)),
                "MISSING_MATERIAL");
        expectBlocker("deliver with components", compileMutated(root, r -> goal(r, 5, "c5_deliver_iron_ingot")
                .put("facilityComponents", new TreeMap<>(Map.of("CHEST", num(1))))), "INVALID_DELIVER_SHAPE");
        expectBlocker("non-atomic verify", compileMutated(root, r -> goal(r, 5, "c5_verify_smelt_rig").put("verifyAllAtomicReadOnly", false)),
                "NON_ATOMIC_FACILITY_VERIFY");
        expectBlocker("verify without components", compileMutated(root, r -> goal(r, 5, "c5_verify_smelt_rig").put("slimefunComponents", List.of())),
                "MISSING_FACILITY_COMPONENTS");
        expectBlocker("node visit with coupon shortcut", compileMutated(root, r -> goal(r, 5, "c5_inspect_workshop_site")
                .put("disallowCoordCouponShortcut", false)), "MISSING_SHORTCUT_GUARD");
        expectBlocker("npc two refs", compileMutated(root, r -> goal(r, 5, "c5_npc_brief")
                .put("siteRefs", List.of("TBD_FIELD_SURVEY_ENGINEER_NPC", "candidate_w1_west_hub"))), "MISSING_NPC_REF");
        expectBlocker("weak combat filters", compileMutated(root, r -> goal(r, 6, "c6_patrol_lit_perimeter")
                .put("requirePlayerDamage", false)), "WEAK_COMBAT_FILTERS");
        expectBlocker("team order without machine", compileMutated(root, r -> goal(r, 5, "c5_team_furnace_batch").put("slimefunMachineId", null)),
                "MISSING_SLIMEFUN_MACHINE");
        expectBlocker("team order guesses owner", compileMutated(root, r -> goal(r, 5, "c5_team_furnace_batch").put("noGuessedPersonalOwner", false)),
                "UNSAFE_OWNER_FABRICATION");
        expectBlocker("defense without lease service", compileMutated(root, r -> goal(r, 8, "c8_signal_station_defense").put("leaseServiceRef", null)),
                "MISSING_LEASE_SERVICE");
        expectBlocker("defense blocked by daily cd", compileMutated(root, r -> goal(r, 8, "c8_signal_station_defense")
                .put("blockedByDailyStationCd", true)), "DAILY_LEASE_CONFLICT");
        expectBlocker("bonus condition mandatory", compileMutated(root, r -> {
            goal(r, 8, "c8_opt_zero_core_damage").put("mandatory", true);
            goal(r, 8, "c8_opt_zero_core_damage").put("weightPct", num(0));
        }), "BONUS_CONDITION_NOT_OPTIONAL");
        expectBlocker("hybrid target mismatch", compileMutated(root, r -> goal(r, 7, "c7_joint_rescue_group").put("target", num(47))),
                "INVALID_HYBRID_RESCUE_SHAPE");
        expectBlocker("hybrid track credit mismatch", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> track = (Map<String, Object>) ((List<Object>) goal(r, 7, "c7_joint_rescue_group").get("oneOfTracks")).get(1);
            track.put("creditPerEvent", num(4));
        }), "ONE_OF_NORMALIZATION_MISMATCH");
        expectBlocker("hybrid single track", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            List<Object> hybridTracks = new ArrayList<>((List<Object>) goal(r, 7, "c7_joint_rescue_group").get("oneOfTracks"));
            hybridTracks.remove(1);
            goal(r, 7, "c7_joint_rescue_group").put("oneOfTracks", hybridTracks);
        }), "INVALID_ONE_OF_GROUP");
        expectBlocker("p1 check direct setState", compileMutated(root, r -> goal(r, 8, "c8_verify_p1_investigated").put("noDirectSetState", false)),
                "P1_DIRECT_STATE_FORBIDDEN");
        expectBlocker("p1 unknown state", compileMutated(root, r -> goal(r, 8, "c8_verify_p1_investigated")
                .put("requiredStates", List.of("TELEPORTED"))), "UNKNOWN_P1_STATE");
        expectBlocker("boat route block ships", compileMutated(root, r -> goal(r, 8, "c8_boat_route_run").put("allowBlockShips", true)),
                "UNREALISTIC_BOAT_ROUTE");
        expectBlocker("boat route no real water", compileMutated(root, r -> goal(r, 8, "c8_boat_route_run").put("requireRealWater", false)),
                "UNREALISTIC_BOAT_ROUTE");
        expectBlocker("grid proof guesses owner", compileMutated(root, r -> goal(r, 13, "c13_grid_sustained_load_proof")
                .put("noGuessedPersonalOwner", false)), "UNSAFE_OWNER_FABRICATION");
        expectBlocker("unknown native impl status", compileMutated(root, r -> goal(r, 10, "c10_auto_craft_batch_proof")
                .put("nativeImplStatus", "SHIPPED")), "NATIVE_IMPL_STATUS_UNKNOWN");

        // chapter policies
        expectBlocker("p1 binding misplaced", compileMutated(root, r -> chapter(r, 9)
                .put("p1OldSignalStationBinding", chapter(r, 8).get("p1OldSignalStationBinding"))), "P1_BINDING_MISPLACED");
        expectBlocker("p1 binding direct setState", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> b = (Map<String, Object>) chapter(r, 8).get("p1OldSignalStationBinding");
            b.put("noDirectSetState", false);
        }), "P1_DIRECT_STATE_FORBIDDEN");
        expectBlocker("p1 binding milestone mismatch", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> b = (Map<String, Object>) chapter(r, 8).get("p1OldSignalStationBinding");
            b.put("newSeasonMilestone", "BOGUS_MILESTONE");
        }), "P1_BINDING_MILESTONE_MISMATCH");
        expectBlocker("route reuse namespace mismatch", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) chapter(r, 12).get("p1RouteReusePolicy");
            p.put("receiptNamespace", "eraX_other_namespace");
        }), "ROUTE_REUSE_NAMESPACE_MISMATCH");
        expectBlocker("route reuse allows C8 receipt", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) chapter(r, 12).get("p1RouteReusePolicy");
            p.put("disallowReusingC8RouteReceipt", false);
        }), "ROUTE_REUSE_POLICY_VIOLATION");
        expectBlocker("finale misplaced", compileMutated(root, r -> chapter(r, 15)
                .put("seasonFinalePolicy", chapter(r, 16).get("seasonFinalePolicy"))), "FINALE_POLICY_MISPLACED");
        expectBlocker("finale fifth era", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> f = (Map<String, Object>) chapter(r, 16).get("seasonFinalePolicy");
            f.put("finalEraIndex", num(4));
        }), "FIFTH_ERA_OR_DIFFICULTY_FORBIDDEN");
        expectBlocker("finale milestone mismatch", compileMutated(root, r -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> f = (Map<String, Object>) chapter(r, 16).get("seasonFinalePolicy");
            f.put("permanentMonumentMilestone", "BOGUS_MONUMENT");
        }), "FINALE_MILESTONE_MISMATCH");
        expectBlocker("finale non sequential", compileMutated(root, r -> goal(r, 16, "c16_dawn_defense_phase")
                .put("releasesLeaseBeforeNextGoal", false)), "FINALE_PHASES_NOT_SEQUENTIAL");

        // ---- 7. expected blockers never hide structural defects ----
        CompileResult mixed = compileMutated(root, r -> {
            goal(r, 5, "c5_deliver_iron_ingot").put("weightPct", num(7));
            goal(r, 5, "c5_npc_brief").put("operationKind", "ENERGY_GRID_LOAD_PROOF");
        });
        check(mixed.hasBlockerCode("WEIGHT_SUM_NOT_100"), "weight defect visible alongside pending-native blocker");
        check(mixed.hasBlockerCode("PENDING_NATIVE_OPERATOR"), "pending-native blocker visible alongside weight defect");
        check(mixed.structuralDefects().stream().anyMatch(i -> i.code().equals("WEIGHT_SUM_NOT_100")),
                "structuralDefects excludes only documented candidate blockers");
        check(mixed.structuralDefects().stream().noneMatch(i -> i.code().equals("PENDING_NATIVE_OPERATOR")),
                "pending-native blockers are classified as expected, not structural");

        // ---- 8. export is deterministic JSON and never claims activation ----
        String summaryA = FullSeasonCompiler.exportSummaryJson(result);
        String summaryB = FullSeasonCompiler.exportSummaryJson(FullSeasonCompiler.compile(manifest));
        check(summaryA.equals(summaryB), "summary export deterministic");
        Map<String, Object> summary = FullSeasonJson.parseObject(summaryA, "summary");
        check(Boolean.FALSE.equals(summary.get("activationAllowed")), "summary activationAllowed=false");
        check(Integer.toString(17).equals(String.valueOf(((List<?>) summary.get("pendingNativeGoals")).size())),
                "summary lists 17 pending goals");
        check(summary.containsKey("structuralDefectCount"), "summary carries structuralDefectCount");

        System.out.println("FullSeasonCompilerTest PASS=" + pass
                + " CHAPTERS=16 GOALS=" + topLevelGoals + " TRACKS=" + tracks
                + " PENDING_KINDS=" + result.pendingNativeOperatorKinds().size()
                + " PENDING_GOALS=" + result.pendingNativeGoals().size()
                + " BLOCKERS=" + result.blockers().size() + " WARNINGS=" + result.warnings().size()
                + " MANIFEST_SIG=" + result.manifestSignature());
    }
}
