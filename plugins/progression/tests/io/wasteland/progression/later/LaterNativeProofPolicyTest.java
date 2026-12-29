package io.wasteland.progression.later;

import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import io.wasteland.progression.later.LaterEvidence.NativeProofVerdict;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeComponent;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeKind;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeRegistration;
import io.wasteland.progression.later.LaterNativeProofRegistry.CompletedSlot;
import java.util.List;
import java.util.UUID;

/**
 * Representative positive/negative pure-policy test for the ONE shared bounded C10/C13 window /
 * registration / receipt-slot design. No Bukkit, no filesystem, no commands, no ledger. Real native
 * boundary acceptance (Slimefun/Networks/EnergyNet) is explicitly left to ROOT targeted QA verification.
 *
 * Usage: LaterNativeProofPolicyTest
 */
public final class LaterNativeProofPolicyTest {
    private static int checks = 0;
    private static final UUID QA = UUID.fromString("402ccf6f-19ad-35cc-8e79-12d40a4079f5");

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static NativeRegistration c10(String goal, String world, String site, UUID owner, boolean viewer, boolean dup) {
        List<NativeComponent> cs = new java.util.ArrayList<>();
        cs.add(new NativeComponent("CONTROLLER", "NTW_CONTROLLER", 2, 86, 12));
        cs.add(new NativeComponent("AUTO_CRAFTER", "NTW_AUTO_CRAFTER", 4, 86, 14));
        cs.add(new NativeComponent("CELL", "NTW_CELL", 5, 86, 13));
        if (viewer) cs.add(new NativeComponent("VIEWER", "NTW_EXPANSION_ITEM_FLOW_VIEWER", dup ? 4 : 6, 86, 14));
        return new NativeRegistration(NativeKind.NETWORK_IO_BATCH, goal, world, site, owner, cs);
    }

    private static NativeRegistration c13(String goal, String world, String site, UUID owner, int caps) {
        List<NativeComponent> cs = new java.util.ArrayList<>();
        cs.add(new NativeComponent("COAL_GENERATOR", "COAL_GENERATOR", 2, 86, 12));
        cs.add(new NativeComponent("SOLAR_GENERATOR", "SOLAR_GENERATOR", 4, 86, 12));
        cs.add(new NativeComponent("ENERGY_REGULATOR", "ENERGY_REGULATOR", 3, 86, 12));
        cs.add(new NativeComponent("CONSUMER", "ELECTRIC_FURNACE", 3, 86, 11));
        for (int i = 0; i < caps; i++) {
            cs.add(new NativeComponent("CAPACITOR", "NTW_CAPACITOR_1", 3 + i, 86, 13 + i));
        }
        return new NativeRegistration(NativeKind.ENERGY_GRID_LOAD, goal, world, site, owner, cs);
    }

    private static void registrationPolicy() {
        check(LaterNativeProofPolicy.validateRegistration(c10("c10_auto_craft_batch_proof", "wasteland",
                "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA, true, false)).allowed(), "valid C10 registration accepted");
        check(!LaterNativeProofPolicy.validateRegistration(c10("c10_auto_craft_batch_proof", "wasteland",
                "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA, false, false)).allowed(), "C10 missing native viewer rejected");
        check(!LaterNativeProofPolicy.validateRegistration(c10("c10_auto_craft_batch_proof", "wasteland",
                "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA, true, true)).allowed(), "C10 duplicate position rejected");
        check(!LaterNativeProofPolicy.validateRegistration(c10("c10_auto_craft_batch_proof", "wasteland",
                "TBD_FIELD_SURVEY_C10_NETWORK_HUB", null, true, false)).allowed(), "C10 missing owner representative rejected");
        check(LaterNativeProofPolicy.validateRegistration(c13("c13_grid_sustained_load_proof", "wasteland",
                "candidate_w1_west_hub", QA, 1)).allowed(), "valid C13 registration accepted");
        check(!LaterNativeProofPolicy.validateRegistration(c13("c13_grid_sustained_load_proof", "wasteland",
                "candidate_w1_west_hub", QA, 0)).allowed(), "C13 without capacitor rejected");
        check(!LaterNativeProofPolicy.validateRegistration(c13("c13_grid_sustained_load_proof", "wasteland",
                "candidate_w1_west_hub", QA, 5)).allowed(), "C13 over capacitor bound rejected");
        NativeRegistration badSolar = new NativeRegistration(NativeKind.ENERGY_GRID_LOAD, "c13_grid_sustained_load_proof",
                "wasteland", "candidate_w1_west_hub", QA, List.of(
                new NativeComponent("COAL_GENERATOR", "COAL_GENERATOR", 2, 86, 12),
                new NativeComponent("SOLAR_GENERATOR", "COAL_GENERATOR", 4, 86, 12),
                new NativeComponent("ENERGY_REGULATOR", "ENERGY_REGULATOR", 3, 86, 12),
                new NativeComponent("CONSUMER", "ELECTRIC_FURNACE", 3, 86, 11),
                new NativeComponent("CAPACITOR", "NTW_CAPACITOR_1", 3, 86, 13)));
        check(!LaterNativeProofPolicy.validateRegistration(badSolar).allowed(), "C13 wrong solar id rejected");
    }

    private static void canonicalItems() {
        check(LaterNativeProofPolicy.matchesNetworkItems(
                List.of(new RecipeItem("OAK_PLANKS", 2)), List.of(new RecipeItem("STICK", 4)), 1),
                "C10 one batch 2 planks -> 4 sticks accepted");
        check(LaterNativeProofPolicy.matchesNetworkItems(
                List.of(new RecipeItem("OAK_PLANKS", 8)), List.of(new RecipeItem("STICK", 16)), 4),
                "C10 four batch cap accepted");
        check(!LaterNativeProofPolicy.matchesNetworkItems(
                List.of(new RecipeItem("OAK_PLANKS", 2)), List.of(new RecipeItem("STICK", 3)), 1),
                "C10 wrong output amount rejected");
        check(!LaterNativeProofPolicy.matchesNetworkItems(
                List.of(new RecipeItem("OAK_PLANKS", 2)), List.of(new RecipeItem("STICK", 4)), 5),
                "C10 over canonical four-batch cap rejected");
        check(!LaterNativeProofPolicy.matchesNetworkItems(
                List.of(new RecipeItem("IRON_INGOT", 1)), List.of(new RecipeItem("HOPPER", 1)), 1),
                "C10 ordinary arbitrary recipe rejected");
        check(LaterNativeProofPolicy.matchesGridMachines(List.of("ELECTRIC_FURNACE")), "C13 canonical consumer list accepted");
        check(!LaterNativeProofPolicy.matchesGridMachines(List.of("COAL_GENERATOR", "SOLAR_GENERATOR")),
                "C13 generators-only claim rejected");
        check(!LaterNativeProofPolicy.matchesGridMachines(List.of()), "C13 empty machine claim rejected");
        check(LaterNativeProofPolicy.validLoadTicks(1) && LaterNativeProofPolicy.validLoadTicks(LaterNativeProofPolicy.C13_MAX_LOAD_TICKS),
                "C13 load ticks bounds accepted");
        check(!LaterNativeProofPolicy.validLoadTicks(0) && !LaterNativeProofPolicy.validLoadTicks(LaterNativeProofPolicy.C13_MAX_LOAD_TICKS + 1),
                "C13 load ticks out of bounds rejected");
        NativeProofVerdict v = NativeProofVerdict.accepted(1, QA, List.of(), 0, "ok");
        check(v.verified() && v.units() == 1 && QA.equals(v.creditedPlayer()), "typed verdict carries verified units/actor");
        check(!NativeProofVerdict.denied("X", "y").verified(), "typed denied verdict never verifies");
    }

    private static void registryLifecycle() {
        LaterNativeProofRegistry registry = new LaterNativeProofRegistry();
        long t0 = 100_000L;
        String a = registry.open(NativeKind.NETWORK_IO_BATCH, "c10_auto_craft_batch_proof", "wasteland",
                "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA, t0);
        check(a != null && a.startsWith("c10-"), "C10 window token issued");
        check(registry.open(NativeKind.NETWORK_IO_BATCH, "c10_auto_craft_batch_proof", "wasteland",
                "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA, t0 + 10L) == null, "second C10 window rejected while one is active");
        // Independent C13 window may be active at the same time under the same shared bounded registry.
        String b = registry.open(NativeKind.ENERGY_GRID_LOAD, "c13_grid_sustained_load_proof", "wasteland",
                "candidate_w1_west_hub", QA, t0);
        check(b != null && b.startsWith("c13-"), "C13 window token issued by same shared registry");
        check(registry.recordScan(NativeKind.NETWORK_IO_BATCH, a, t0), "first scan accepted at window start");
        check(!registry.recordScan(NativeKind.NETWORK_IO_BATCH, a, t0 + 100L), "too-fast scan rejected (low frequency)");
        check(registry.recordScan(NativeKind.NETWORK_IO_BATCH, a, t0 + 1_000L), "next low-frequency scan accepted");
        check(!registry.recordScan(NativeKind.NETWORK_IO_BATCH, "c10-forged", t0 + 2_000L), "forged scan token rejected");

        CompletedSlot forged = new CompletedSlot(NativeKind.NETWORK_IO_BATCH, "c10-forged",
                "c10_auto_craft_batch_proof", "wasteland", "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA,
                1, List.of(new RecipeItem("OAK_PLANKS", 2)), List.of(new RecipeItem("STICK", 4)),
                List.of(), 0, t0 + 1_000L, t0 + 1_000L, "");
        check(!registry.complete(forged), "ordinary arbitrary/forged proof token cannot complete a slot");
        CompletedSlot wrongActor = new CompletedSlot(NativeKind.NETWORK_IO_BATCH, a,
                "c10_auto_craft_batch_proof", "wasteland", "TBD_FIELD_SURVEY_C10_NETWORK_HUB",
                UUID.randomUUID(), 1, List.of(new RecipeItem("OAK_PLANKS", 2)), List.of(new RecipeItem("STICK", 4)),
                List.of(), 0, t0 + 1_000L, t0 + 1_000L, "");
        check(!registry.complete(wrongActor), "slot with non-registered actor rejected");
        CompletedSlot badItems = new CompletedSlot(NativeKind.NETWORK_IO_BATCH, a,
                "c10_auto_craft_batch_proof", "wasteland", "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA,
                1, List.of(new RecipeItem("IRON_INGOT", 1)), List.of(new RecipeItem("HOPPER", 1)),
                List.of(), 0, t0 + 1_000L, t0 + 1_000L, "");
        check(!registry.complete(badItems), "slot with non-canonical recipe rejected");
        CompletedSlot ok = new CompletedSlot(NativeKind.NETWORK_IO_BATCH, a,
                "c10_auto_craft_batch_proof", "wasteland", "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA,
                4, List.of(new RecipeItem("OAK_PLANKS", 8)), List.of(new RecipeItem("STICK", 16)),
                List.of(), 0, t0 + 1_000L, t0 + 1_000L, "");
        check(registry.complete(ok), "one-shot completed C10 slot registered");
        CompletedSlot claimed = registry.claim(NativeKind.NETWORK_IO_BATCH, a);
        check(claimed != null && claimed.units() == 4, "registered slot claimable once");
        check(registry.claim(NativeKind.NETWORK_IO_BATCH, a) == null, "duplicate same slot/receipt claim rejected");
        check(registry.claim(NativeKind.ENERGY_GRID_LOAD, a) == null, "cross-kind slot claim rejected");

        // C13 complete needs exactly 6 consecutive segments and canonical machines/ticks/gridId.
        CompletedSlot five = new CompletedSlot(NativeKind.ENERGY_GRID_LOAD, b,
                "c13_grid_sustained_load_proof", "wasteland", "candidate_w1_west_hub", QA,
                5, List.of(), List.of(), List.of("ELECTRIC_FURNACE"), 100, t0 + 1_000L, t0 + 1_000L, "grid-1");
        check(!registry.complete(five), "C13 partial five-segment window rejected");
        CompletedSlot six = new CompletedSlot(NativeKind.ENERGY_GRID_LOAD, b,
                "c13_grid_sustained_load_proof", "wasteland", "candidate_w1_west_hub", QA,
                6, List.of(), List.of(), List.of("ELECTRIC_FURNACE"), 100, t0 + 1_000L, t0 + 1_000L, "grid-1");
        check(registry.complete(six), "C13 six-segment slot registered");
        check(registry.claim(NativeKind.ENERGY_GRID_LOAD, b) != null, "C13 slot claimable once");
        check(registry.claim(NativeKind.ENERGY_GRID_LOAD, b) == null, "C13 duplicate claim rejected");

        // Aborted window / timeout can never complete.
        String c = registry.open(NativeKind.NETWORK_IO_BATCH, "c10_auto_craft_batch_proof", "wasteland",
                "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA, t0 + 2_000L);
        check(c != null, "new window after previous consumed");
        registry.abort(NativeKind.NETWORK_IO_BATCH, c);
        CompletedSlot aborted = new CompletedSlot(NativeKind.NETWORK_IO_BATCH, c,
                "c10_auto_craft_batch_proof", "wasteland", "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA,
                1, List.of(new RecipeItem("OAK_PLANKS", 2)), List.of(new RecipeItem("STICK", 4)),
                List.of(), 0, t0 + 3_000L, t0 + 3_000L, "");
        check(!registry.complete(aborted), "aborted window cannot complete");
        String d = registry.open(NativeKind.NETWORK_IO_BATCH, "c10_auto_craft_batch_proof", "wasteland",
                "TBD_FIELD_SURVEY_C10_NETWORK_HUB", QA, t0 + 4_000L);
        check(d != null && !registry.recordScan(NativeKind.NETWORK_IO_BATCH, d,
                t0 + 4_000L + LaterNativeProofPolicy.NETWORK_WINDOW_TTL_MS + 1L), "outside-window scan rejected");
    }

    public static void main(String[] args) {
        registrationPolicy();
        canonicalItems();
        registryLifecycle();
        System.out.println("LATER_NATIVE_PROOF_POLICY_TEST_PASS checks=" + checks);
    }
}
