package io.wasteland.progression.era1;

import static io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * End-to-end integration test for 17-era1-binding-candidate:
 * - Full C1..C4 synthetic replay through REAL 15 SeasonLedger (no simulator replacing ledger)
 * - Real C3 hybrid_rescue track (medical reserve/confirm + kills + truncation + cross-lane dedup + no bypass)
 * - Real frozen per-chapter structured JSON binding (<=64 KiB), cold reload & decode with zero external file
 * - External JSON mutation after chapter open refused; inactive future chapters may update
 * - Production era1-content.json strict validation (7 unauthorized site blockers, 0 hybrid blocker, activationAllowed=false)
 */
public final class Era1LedgerBindingIntegrationTest {
    private static int pass = 0;

    private static final UUID ALICE = UUID.fromString("00000000-0000-0000-0000-00000000a11c");
    private static final UUID BOB = UUID.fromString("00000000-0000-0000-0000-00000000b0b0");

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        pass++;
    }

    private static void expectThrows(Class<? extends Throwable> expected, ThrowingRunnable r, String msg) {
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

    private static void doDonate(SeasonLedger sl, String txId, int ch, String goalId, UUID p, int amt) {
        PendingDonationTx tx = sl.reserveDonationTx(txId, ch, goalId, p, amt).orElseThrow();
        check(tx.amount() == amt, "reserveDonationTx " + txId + " == " + amt);
        check(sl.resolveDonationTx(txId, true), "resolveDonationTx " + txId);
    }

    private static void verifyPoolConserved(SeasonLedger sl, int ch, FrozenChapterRules rules, UUID... players) {
        for (var e : rules.sharedPool().entrySet()) {
            int sum = 0;
            for (UUID u : players) {
                sum += sl.receiptItems(ch, u).getOrDefault(e.getKey(), 0);
            }
            check(sum == e.getValue(), "ch" + ch + " sharedPool conserved for " + e.getKey() + " (" + sum + "==" + e.getValue() + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("era1-binding-integration");
        Path prodJson = args.length > 1 ? Path.of(args[1]) : Path.of("resources", Era1Catalog.DEFAULT_CONTENT_JSON);
        Files.createDirectories(tmpDir);

        testProductionContentFrozenJsonAndGating(prodJson);
        testFullEra1C1ToC4RealLedgerReplay(tmpDir.resolve("replay-c1-c4"));
        testExternalJsonMutationIsolationAndFutureChapterUpdate(tmpDir.resolve("external-mutation"));
        testFrozenDecodeNegativeAndTamperGuards(tmpDir.resolve("decode-negative"));

        System.out.println("ERA1_LEDGER_BINDING_INTEGRATION_TEST PASS=" + pass);
    }

    // ------------------------------------------------------------------
    // 1. Production era1-content.json: real frozen per-chapter JSON + 7 site blockers + 0 hybrid blocker
    // ------------------------------------------------------------------
    private static void testProductionContentFrozenJsonAndGating(Path prodJson) {
        Era1Manifest prod = Era1Catalog.loadProductionCandidateManifest(prodJson);
        CompiledEra1Bundle bundle = Era1Compiler.compile(prod);

        check(!bundle.report().activationAllowed(), "prod activationAllowed MUST remain false");
        check(bundle.report().blockers().size() == 7, "prod has exact 7 UNAUTHORIZED_SITE_REF blockers");
        check(bundle.report().blockers().stream().allMatch(b -> "UNAUTHORIZED_SITE_REF".equals(b.code())),
                "all 7 prod blockers are UNAUTHORIZED_SITE_REF");
        check(!bundle.report().hasBlockerCode("STRICT_LEDGER_HYBRID_BLOCKER"), "C3 hybrid blocker is solved");
        check(bundle.chapters().size() == 4, "all 4 chapters compiled");

        for (int ch = 1; ch <= 4; ch++) {
            CompiledChapterBundle cb = bundle.chapters().get(ch);
            FrozenChapterRules fr = cb.frozenRules();
            check(fr.hasContentBinding(), "prod ch" + ch + " has real frozen content binding");
            ChapterContentBinding binding = fr.contentBinding();
            check(Era1Models.FROZEN_CHAPTER_JSON_FORMAT.equals(binding.contentFormat()),
                    "prod ch" + ch + " contentFormat == era1-chapter-json/v1");
            check(binding.payloadByteLength() > 200 && binding.payloadByteLength() <= MAX_CHAPTER_CONTENT_BYTES,
                    "prod ch" + ch + " frozen JSON bytes bounded <= 64 KiB (" + binding.payloadByteLength() + ")");
            check(cb.contentSignature().equals(binding.contentHash()),
                    "prod ch" + ch + " contentSignature aligns 1:1 with actual frozen JSON bytes");
            check(cb.combinedBindingHash().equals(binding.combinedBindingHash()),
                    "prod ch" + ch + " combinedBindingHash aligns 1:1 with SeasonModels");

            // Decode directly from FrozenChapterRules with zero external file
            FrozenChapterContentSnapshot decoded = Era1JsonLoader.decodeFrozenChapterFromRules(fr);
            check(decoded.chapter().chapterId() == ch, "decoded prod ch" + ch + " id match");
            check(decoded.chapter().goals().size() == cb.definition().goals().size(), "decoded prod ch" + ch + " goal count");
            check(decoded.relevantSites().size() < prod.siteRegistry().size(),
                    "prod ch" + ch + " relevantSites contains only chapter-relevant sites (no full-era duplication)");
            if (ch == 3) {
                GoalSpec c3Hybrid = fr.goals().stream()
                        .filter(g -> g.goalId().equals("c3_rescue_group")).findFirst().orElseThrow();
                check(HYBRID_RESCUE_KIND.equals(c3Hybrid.kind()) && c3Hybrid.target() == 48 && c3Hybrid.weightPct() == 40,
                        "prod C3 c3_rescue_group compiled with explicit hybrid_rescue kind (target=48, weight=40)");
            }
        }
    }

    // ------------------------------------------------------------------
    // 2. Full C1 -> C2 -> C3 -> C4 real SeasonLedger replay + cold reload decode
    // ------------------------------------------------------------------
    private static void testFullEra1C1ToC4RealLedgerReplay(Path dir) throws Exception {
        Files.createDirectories(dir);
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        CompiledEra1Bundle bundle = Era1Compiler.compile(syn);
        check(bundle.report().blockers().isEmpty() && bundle.report().warnings().isEmpty(),
                "TEST_ONLY synthetic compiles with 0 blockers and 0 warnings");

        Path ledgerPath = dir.resolve("era1-full-replay.ledger");
        FrozenChapterRules c1 = bundle.frozenRulesFor(1);
        FrozenChapterRules c2 = bundle.frozenRulesFor(2);
        FrozenChapterRules c3 = bundle.frozenRulesFor(3);
        FrozenChapterRules c4 = bundle.frozenRulesFor(4);

        try (SeasonLedger sl = SeasonLedger.createNew(ledgerPath, syn.seasonId(), c1)) {
            // --- C1 ---
            check(sl.isChapterOpen(1) && sl.hasFrozenContentBinding(1), "C1 open with frozen content");
            // Stage 1
            check(sl.creditObservation(1, "c1_npc_brief", ALICE, "e-c1-brief", 1) == 1, "C1 s1 brief");
            // Stage 2
            check(sl.creditObservation(1, "c1_verify_shelter", ALICE, "e-c1-shelter", 1) == 1, "C1 s2 shelter");
            doDonate(sl, "e-c1-torch", 1, "c1_deliver_torches", ALICE, 24);
            check(sl.creditObservation(1, "c1_place_fences", BOB, "e-c1-fence", 12) == 12, "C1 s2 fences");
            doDonate(sl, "e-c1-planks", 1, "c1_deliver_supplies_oak_planks", BOB, 32);
            doDonate(sl, "e-c1-coal", 1, "c1_deliver_supplies_coal", BOB, 16);
            doDonate(sl, "e-c1-bread", 1, "c1_deliver_supplies_bread", BOB, 12);
            // Stage 3
            check(sl.creditObservation(1, "c1_patrol_clear", ALICE, "e-c1-patrol", 12) == 12, "C1 s3 patrol");
            check(sl.creditObservation(1, "c1_npc_debrief", BOB, "e-c1-debrief", 1) == 1, "C1 s3 debrief");
            check(sl.isChapterCompleted(1), "C1 completed atomically");
            verifyPoolConserved(sl, 1, c1, ALICE, BOB);

            // --- C2 ---
            sl.openChapter(c2);
            check(sl.isChapterOpen(2) && sl.hasFrozenContentBinding(2), "C2 open with frozen content");
            // Stage 1
            check(sl.creditObservation(2, "c2_npc_order", ALICE, "e-c2-order", 1) == 1, "C2 s1 order");
            check(sl.creditObservation(2, "c2_visit_dock_marker", ALICE, "e-c2-dock", 1) == 1, "C2 s1 dock");
            // Stage 2
            check(sl.creditObservation(2, "c2_harvest_wheat", ALICE, "e-c2-wheat", 32) == 32, "C2 s2 wheat");
            check(sl.creditObservation(2, "c2_harvest_root_crops_potatoes", BOB, "e-c2-potato", 16) == 16, "C2 s2 potato");
            check(sl.creditObservation(2, "c2_harvest_root_crops_carrots", BOB, "e-c2-carrot", 16) == 16, "C2 s2 carrot");
            doDonate(sl, "e-c2-bread", 2, "c2_deliver_rations_bread", ALICE, 24);
            doDonate(sl, "e-c2-bp", 2, "c2_deliver_rations_baked_potato", BOB, 24);
            doDonate(sl, "e-c2-beef", 2, "c2_deliver_rations_cooked_beef", ALICE, 16);
            // Stage 3
            check(sl.creditObservation(2, "c2_verify_granary_blocks", ALICE, "e-c2-granary", 1) == 1, "C2 s3 granary");
            doDonate(sl, "e-c2-barrel", 2, "c2_deliver_crates_barrel", BOB, 2);
            doDonate(sl, "e-c2-planks", 2, "c2_deliver_crates_oak_planks", BOB, 24);
            doDonate(sl, "e-c2-torch", 2, "c2_deliver_crates_torch", ALICE, 16);
            // Stage 4
            check(sl.creditObservation(2, "c2_granary_clear", BOB, "e-c2-clear", 12) == 12, "C2 s4 clear");
            check(sl.creditObservation(2, "c2_granary_accept", ALICE, "e-c2-accept", 1) == 1, "C2 s4 accept");
            check(sl.isChapterCompleted(2), "C2 completed atomically");
            verifyPoolConserved(sl, 2, c2, ALICE, BOB);

            // --- C3 (REAL hybrid_rescue track) ---
            sl.openChapter(c3);
            check(sl.isChapterOpen(3) && sl.hasFrozenContentBinding(3), "C3 open with frozen content");
            // Stage 1
            check(sl.creditObservation(3, "c3_npc_brief", ALICE, "e-c3-brief", 1) == 1, "C3 s1 brief");
            check(sl.creditObservation(3, "c3_triage_recon", ALICE, "e-c3-recon", 1) == 1, "C3 s1 recon");
            // Stage 2
            doDonate(sl, "e-c3-paper", 3, "c3_deliver_dressings_paper", ALICE, 24);
            doDonate(sl, "e-c3-bottle", 3, "c3_deliver_dressings_glass_bottle", ALICE, 12);
            doDonate(sl, "e-c3-wool", 3, "c3_deliver_dressings_white_wool", BOB, 4);
            doDonate(sl, "e-c3-melon", 3, "c3_deliver_reagents_glistering_melon_slice", BOB, 2);
            doDonate(sl, "e-c3-honey", 3, "c3_deliver_reagents_honey_bottle", BOB, 1);
            check(sl.currentActiveStage(3) == 3, "C3 reached stage 3 (c3_rescue_group)");

            // Generic paths strictly blocked on c3_rescue_group
            expectThrows(IllegalArgumentException.class,
                    () -> sl.creditObservation(3, "c3_rescue_group", ALICE, "e-c3-bypass-obs", 48),
                    "C3 hybrid rejects generic creditObservation");
            expectThrows(IllegalArgumentException.class,
                    () -> sl.reserveDonationTx("e-c3-bypass-don", 3, "c3_rescue_group", ALICE, 16),
                    "C3 hybrid rejects generic reserveDonationTx");

            // No-effect medical reservation releases cleanly without credit
            PendingHybridMedicalTx noEff = sl.reserveHybridMedicalTx(
                    "e-c3-med-noeff", 3, "c3_rescue_group", ALICE, "bandage").orElseThrow();
            check(sl.creditHybridKill(3, "c3_rescue_group", BOB, "e-c3-kill-blocked", "zombie") == 0,
                    "pending hybrid medical blocks kills");
            check(sl.resolveHybridMedicalTx(noEff.txId(), false), "confirmed no-effect released");
            check(sl.goalCount(3, "c3_rescue_group") == 0, "no-effect credited 0");

            // 1 verified medical (+16) + cross-lane dedup + 10 kills (+30) + 11th truncated (+2) = 48
            PendingHybridMedicalTx med1 = sl.reserveHybridMedicalTx(
                    "e-c3-med-1", 3, "c3_rescue_group", ALICE, "z_antidote").orElseThrow();
            check(med1.amount() == 16, "C3 medical reserved +16");
            check(sl.resolveHybridMedicalTx("e-c3-med-1", true), "C3 medical confirmed +16");
            check(sl.creditHybridKill(3, "c3_rescue_group", BOB, "e-c3-med-1", "xapocalypse:runner") == 0,
                    "C3 cross-lane dedup blocks medical rawEventId in kill lane");
            for (int k = 1; k <= 10; k++) {
                check(sl.creditHybridKill(3, "c3_rescue_group", BOB, "e-c3-kill-" + k, "xapocalypse:runner") == 3,
                        "C3 kill " + k + " == +3");
            }
            check(sl.creditHybridKill(3, "c3_rescue_group", BOB, "e-c3-kill-11", "xapocalypse:walker") == 2,
                    "C3 11th kill truncated to +2 (exact 48)");
            check(sl.goalCount(3, "c3_rescue_group") == 48, "C3 hybrid capped at 48");
            check(sl.currentActiveStage(3) == 4, "C3 advanced to stage 4");

            // Stage 4
            check(sl.creditObservation(3, "c3_verify_triage", ALICE, "e-c3-triage", 1) == 1, "C3 s4 triage");
            doDonate(sl, "e-c3-seal-p", 3, "c3_deliver_seal_kit_paper", ALICE, 8);
            doDonate(sl, "e-c3-seal-m", 3, "c3_deliver_seal_kit_glistering_melon_slice", BOB, 1);
            check(sl.creditObservation(3, "c3_medic_signoff", ALICE, "e-c3-signoff", 1) == 1, "C3 s4 signoff");
            check(sl.isChapterCompleted(3), "C3 completed atomically");
            verifyPoolConserved(sl, 3, c3, ALICE, BOB);

            // --- C4 (P1-independent emergency outpost) ---
            sl.openChapter(c4);
            check(sl.isChapterOpen(4) && sl.hasFrozenContentBinding(4), "C4 open with frozen content");
            // Stage 1
            check(sl.creditObservation(4, "c4_npc_start", ALICE, "e-c4-start", 1) == 1, "C4 s1 start");
            check(sl.creditObservation(4, "c4_recon_nodes", ALICE, "e-c4-node-1", 1) == 1, "C4 s1 node1");
            check(sl.creditObservation(4, "c4_recon_nodes", BOB, "e-c4-node-2", 1) == 1, "C4 s1 node2");
            check(sl.creditObservation(4, "c4_recon_nodes", ALICE, "e-c4-node-3", 1) == 1, "C4 s1 node3");
            // Stage 2
            doDonate(sl, "e-c4-cu", 4, "c4_deliver_parts_copper_ingot", ALICE, 24);
            doDonate(sl, "e-c4-rs", 4, "c4_deliver_parts_redstone", BOB, 24);
            doDonate(sl, "e-c4-fe", 4, "c4_deliver_parts_iron_ingot", ALICE, 20);
            doDonate(sl, "e-c4-gl", 4, "c4_deliver_parts_glass", BOB, 16);
            doDonate(sl, "e-c4-to", 4, "c4_deliver_parts_torch", ALICE, 24);
            check(sl.creditObservation(4, "c4_verify_relay_facility", ALICE, "e-c4-relay", 1) == 1, "C4 s2 relay");
            check(sl.creditObservation(4, "c4_team_furnace_order", BOB, "e-c4-sf", 1) == 1, "C4 s2 team furnace");
            // Stage 3
            check(sl.creditObservation(4, "c4_opt_zero_core_damage", ALICE, "e-c4-opt-zero", 1) == 1, "C4 s3 optional bonus");
            check(sl.creditObservation(4, "c4_defense_hold", ALICE, "e-c4-defense", 1) == 1, "C4 s3 defense");
            // Stage 4
            check(sl.creditObservation(4, "c4_confirm_outpost", BOB, "e-c4-confirm", 1) == 1, "C4 s4 confirm");
            check(sl.isChapterCompleted(4), "C4 completed atomically");
            verifyPoolConserved(sl, 4, c4, ALICE, BOB);
            check(sl.isEraReadyToAdvance(), "Era I ready to advance after C1..C4 completed");
        }

        // Cold reopen with ZERO external files -> decode all 4 frozen structured chapters directly from ledger!
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, syn.seasonId())) {
            check(reopened.isEraReadyToAdvance(), "reopened ledger preserves Era I ready to advance");
            for (int ch = 1; ch <= 4; ch++) {
                FrozenChapterContentSnapshot decoded = Era1JsonLoader.decodeFrozenChapterFromLedger(reopened, ch).orElseThrow();
                check(decoded.chapter().chapterId() == ch, "cold-reopened decoded ch" + ch);
                if (ch == 3) {
                    GoalMetadata g3 = decoded.chapter().goals().stream()
                            .filter(g -> g.goalId().equals("c3_rescue_group")).findFirst().orElseThrow();
                    check(g3.oneOfTracks().size() == 2, "cold-reopened C3 preserves both hybrid tracks & filters");
                }
                if (ch == 4) {
                    check(!decoded.chapter().modifiesP1OldSignalStationState()
                                    && !decoded.chapter().grantsP1DailySuppliesEarly(),
                            "cold-reopened C4 preserves P1 isolation flags");
                    EraRankCoordCouponPolicy rp = decoded.chapter().rewardDefinition().eraRankCoordCouponPolicy();
                    check(rp != null && rp.rank1() == 3 && rp.rank2() == 1 && rp.rank3() == 1 && !rp.fillEmptyRanks(),
                            "cold-reopened C4 preserves Era I top-3 3/1/1 coord coupon policy");
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 3. External JSON mutation after C1 open: C1 immutable, deleted file ok, future C2 may update
    // ------------------------------------------------------------------
    private static void testExternalJsonMutationIsolationAndFutureChapterUpdate(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path extJson = dir.resolve("external-era1.json");
        Path ledgerPath = dir.resolve("mutation-isolation.ledger");

        Era1Manifest initial = Era1Catalog.buildTestOnlySyntheticManifest();
        String initialJson = Era1JsonLoader.toPrettyJson(initial);
        Files.writeString(extJson, initialJson, StandardCharsets.UTF_8);

        CompiledEra1Bundle b1 = Era1Compiler.compile(Era1JsonLoader.load(extJson));
        FrozenChapterRules c1Orig = b1.frozenRulesFor(1);

        // Mutate external JSON on disk AFTER compiling C1:
        // - Change C1 c1_deliver_torches itemMaterial TORCH -> COAL
        // - Change C2 c2_deliver_rations_bread itemMaterial BREAD -> COOKED_BEEF
        String mutatedJson = initialJson
                .replace("\"goalId\": \"c1_deliver_torches\",\n          \"stageIndex\": 2,\n          \"mandatory\": true,\n          \"operationKind\": \"DELIVER\",\n          \"target\": 24,\n          \"weightPct\": 10,\n          \"parentDisplayGroup\": null,\n          \"itemMaterial\": \"TORCH\"",
                         "\"goalId\": \"c1_deliver_torches\",\n          \"stageIndex\": 2,\n          \"mandatory\": true,\n          \"operationKind\": \"DELIVER\",\n          \"target\": 24,\n          \"weightPct\": 10,\n          \"parentDisplayGroup\": null,\n          \"itemMaterial\": \"COAL\"")
                .replace("\"goalId\": \"c2_deliver_rations_bread\",\n          \"stageIndex\": 2,\n          \"mandatory\": true,\n          \"operationKind\": \"DELIVER\",\n          \"target\": 24,\n          \"weightPct\": 6,\n          \"parentDisplayGroup\": \"c2_deliver_rations\",\n          \"itemMaterial\": \"BREAD\"",
                         "\"goalId\": \"c2_deliver_rations_bread\",\n          \"stageIndex\": 2,\n          \"mandatory\": true,\n          \"operationKind\": \"DELIVER\",\n          \"target\": 24,\n          \"weightPct\": 6,\n          \"parentDisplayGroup\": \"c2_deliver_rations\",\n          \"itemMaterial\": \"COOKED_BEEF\"");
        check(!initialJson.equals(mutatedJson), "external JSON actually mutated for C1 and C2");
        Files.writeString(extJson, mutatedJson, StandardCharsets.UTF_8);
        CompiledEra1Bundle b2 = Era1Compiler.compile(Era1JsonLoader.load(extJson));
        FrozenChapterRules c1Mutated = b2.frozenRulesFor(1);
        FrozenChapterRules c2Updated = b2.frozenRulesFor(2);
        check(c1Orig.rulesHash().equals(c1Mutated.rulesHash()), "core rulesHash unchanged on material edit");
        check(!c1Orig.effectiveBindingHash().equals(c1Mutated.effectiveBindingHash()),
                "combinedBindingHash changed on material edit");

        try (SeasonLedger sl = SeasonLedger.createNew(ledgerPath, initial.seasonId(), c1Orig)) {
            // Re-opening C1 with mutated external JSON is REJECTED
            expectThrows(IllegalStateException.class, () -> sl.openChapter(c1Mutated),
                    "already-open C1 rejects mutated external JSON binding");
            // Re-opening C1 with identical original binding SUCCEEDS
            sl.openChapter(c1Orig);
            pass++;

            // Complete C1
            sl.creditObservation(1, "c1_npc_brief", ALICE, "m-c1-1", 1);
            sl.creditObservation(1, "c1_verify_shelter", ALICE, "m-c1-2", 1);
            doDonate(sl, "m-c1-3", 1, "c1_deliver_torches", ALICE, 24);
            sl.creditObservation(1, "c1_place_fences", ALICE, "m-c1-4", 12);
            doDonate(sl, "m-c1-5", 1, "c1_deliver_supplies_oak_planks", ALICE, 32);
            doDonate(sl, "m-c1-6", 1, "c1_deliver_supplies_coal", ALICE, 16);
            doDonate(sl, "m-c1-7", 1, "c1_deliver_supplies_bread", ALICE, 12);
            sl.creditObservation(1, "c1_patrol_clear", ALICE, "m-c1-8", 12);
            sl.creditObservation(1, "c1_npc_debrief", ALICE, "m-c1-9", 1);
            check(sl.isChapterCompleted(1), "C1 completed");

            // Inactive future chapter C2 MAY open with updated JSON
            sl.openChapter(c2Updated);
            check(sl.isChapterOpen(2), "future chapter C2 opened with updated JSON");
        }

        // Delete external JSON completely! Cold reopen MUST still decode exact frozen C1 (TORCH) & C2 (COOKED_BEEF)
        Files.delete(extJson);
        check(!Files.exists(extJson), "external JSON deleted");

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, initial.seasonId())) {
            FrozenChapterContentSnapshot d1 = Era1JsonLoader.decodeFrozenChapterFromLedger(reopened, 1).orElseThrow();
            GoalMetadata c1Torch = d1.chapter().goals().stream()
                    .filter(g -> g.goalId().equals("c1_deliver_torches")).findFirst().orElseThrow();
            check("TORCH".equals(c1Torch.itemMaterial()),
                    "frozen C1 retained original TORCH despite external JSON edit and deletion");

            FrozenChapterContentSnapshot d2 = Era1JsonLoader.decodeFrozenChapterFromLedger(reopened, 2).orElseThrow();
            GoalMetadata c2Ration = d2.chapter().goals().stream()
                    .filter(g -> g.goalId().equals("c2_deliver_rations_bread")).findFirst().orElseThrow();
            check("COOKED_BEEF".equals(c2Ration.itemMaterial()),
                    "future C2 froze updated COOKED_BEEF cleanly");
        }
    }

    // ------------------------------------------------------------------
    // 4. Negative decode / validation guards
    // ------------------------------------------------------------------
    private static void testFrozenDecodeNegativeAndTamperGuards(Path dir) throws Exception {
        Files.createDirectories(dir);
        FrozenChapterRules legacyUnbound = FrozenChapterRules.freeze(
                "legacy-s", 1, 1, 0, List.of(),
                List.of(new GoalSpec("g1", 1, true, "visit", 1, 100)),
                Map.of("IRON_INGOT", 4)
        );
        expectThrows(Era1JsonLoader.Era1JsonException.class,
                () -> Era1JsonLoader.decodeFrozenChapterFromRules(legacyUnbound),
                "unbound legacy rules rejected by decodeFrozenChapterFromRules");

        FrozenChapterRules wrongFormat = legacyUnbound.withContentBindingUtf8(
                "m1", "era1-canonical-sig/v1", "SIG|v1|not-json");
        expectThrows(Era1JsonLoader.Era1JsonException.class,
                () -> Era1JsonLoader.decodeFrozenChapterFromRules(wrongFormat),
                "wrong contentFormat rejected by decodeFrozenChapterFromRules");

        // Malformed / unknown-field / duplicate-key / missing-field frozen chapter JSON rejected
        expectThrows(Era1JsonLoader.Era1JsonException.class,
                () -> Era1JsonLoader.parseFrozenChapterJson("{not valid json", "malformed"),
                "malformed frozen chapter JSON rejected");
        expectThrows(Era1JsonLoader.Era1JsonException.class,
                () -> Era1JsonLoader.parseFrozenChapterJson("{\"formatVersion\":\"era1-chapter-json/v1\",\"extra\":1}", "unknown"),
                "unknown field in frozen chapter JSON rejected");
        expectThrows(Era1JsonLoader.Era1JsonException.class,
                () -> Era1JsonLoader.parseFrozenChapterJson("{\"formatVersion\":\"era1-chapter-json/v1\",\"formatVersion\":\"era1-chapter-json/v1\"}", "dup"),
                "duplicate key in frozen chapter JSON rejected");

        // Cross-check mismatch: valid C2 frozen JSON attached to C1 core FrozenChapterRules MUST fail
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        CompiledEra1Bundle b = Era1Compiler.compile(syn);
        byte[] c2JsonBytes = b.frozenRulesFor(2).contentBinding().canonicalPayloadBytes();
        FrozenChapterRules mismatched = FrozenChapterRules.freezeWithContent(
                syn.seasonId(), syn.schemaVersion(), 1, 0, List.of(),
                b.frozenRulesFor(1).goals(), b.frozenRulesFor(1).sharedPool(),
                syn.manifestVersion(), Era1Models.FROZEN_CHAPTER_JSON_FORMAT, c2JsonBytes);
        expectThrows(Era1JsonLoader.Era1JsonException.class,
                () -> Era1JsonLoader.decodeFrozenChapterFromRules(mismatched),
                "mismatched chapter payload attached to C1 rules rejected");
    }
}
