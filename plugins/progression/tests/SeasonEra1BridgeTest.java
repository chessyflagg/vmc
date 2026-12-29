package io.wasteland.progression;

import static io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels;
import io.wasteland.progression.season.SeasonModels.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Targeted P3-B0 test suite covering:
 * 1. Core chapter content freeze, durable persistence, canonical encoding/escaping, tamper detection,
 *    reopen without external config, legacy fixture compatibility, and Era1Compiler signature contract.
 * 2. C3 hybrid rescue track (hybrid_rescue: target=48, medical +16 max 3, kill +3 max 16),
 *    truncation, global cross-lane/goal/chapter dedup, no generic API bypass, source-specific ID checks,
 *    pending/paused/stale/no-effect/uncertain cold-reload, fault injection before/after durable write,
 *    and exact 40/100 settlement with zero duplicate awards.
 */
public final class SeasonEra1BridgeTest {
    private static int pass = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        pass++;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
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

    private static FrozenChapterRules simpleChapter(String seasonId, int ch, List<Integer> prereqs) {
        return FrozenChapterRules.freeze(
                seasonId, 1, ch, (ch - 1) / 4, prereqs,
                List.of(
                        new GoalSpec("c" + ch + "_visit", 1, true, "visit", 1, 40),
                        new GoalSpec("c" + ch + "_donate", 2, true, "donate", 4, 60)
                ),
                Map.of("IRON_INGOT", 12, "BREAD", 8)
        );
    }

    private static FrozenChapterRules c3HybridChapter(String seasonId, String payloadUtf8) {
        FrozenChapterRules core = FrozenChapterRules.freeze(
                seasonId, 1, 3, 0, List.of(2),
                List.of(
                        new GoalSpec("c3_npc_brief", 1, true, "visit", 1, 20),
                        new GoalSpec("c3_med_prep", 2, true, "donate", 4, 20),
                        new GoalSpec("c3_rescue_group", 3, true, HYBRID_RESCUE_KIND, 48, 40),
                        new GoalSpec("c3_verify_triage", 4, true, "sfplace", 1, 20),
                        new GoalSpec("c3_opt_sample", 3, false, "kill", 1, 0)
                ),
                Map.of("IRON_INGOT", 30, "COOKED_BEEF", 15, "TORCH", 24)
        );
        return payloadUtf8 == null
                ? core
                : core.withContentBindingUtf8("era1_p3_b1_candidate", "era1-chapter-json/v1", payloadUtf8);
    }

    private static void completeSimpleChapter(SeasonLedger sl, int ch, UUID p) {
        check(sl.creditObservation(ch, "c" + ch + "_visit", p, "ev-c" + ch + "-visit", 1) == 1, "c" + ch + " visit");
        PendingDonationTx tx = sl.reserveDonationTx("ev-c" + ch + "-don", ch, "c" + ch + "_donate", p, 4).orElseThrow();
        check(sl.resolveDonationTx(tx.txId(), true), "c" + ch + " donate resolve");
        check(sl.isChapterCompleted(ch), "c" + ch + " completed");
    }

    private static void advanceC3ToStage3(SeasonLedger sl, UUID p) {
        check(sl.creditObservation(3, "c3_npc_brief", p, "ev-c3-brief", 1) == 1, "c3 stage1");
        PendingDonationTx prep = sl.reserveDonationTx("ev-c3-prep", 3, "c3_med_prep", p, 4).orElseThrow();
        check(sl.resolveDonationTx(prep.txId(), true), "c3 stage2");
        check(sl.currentActiveStage(3) == 3, "c3 now at stage 3");
    }

    private static void rewriteLedgerWithTamper(Path ledgerPath, java.util.function.UnaryOperator<String> mutator) throws Exception {
        String body = DurableCanonicalStore.readBodyReadOnly(ledgerPath);
        String mutated = mutator.apply(body);
        byte[] reframed = DurableCanonicalStore.frameCanonicalBody(mutated);
        Files.write(ledgerPath, reframed);
    }

    public static void main(String[] args) throws Exception {
        Path root = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("season-era1-bridge-test");
        Files.createDirectories(root);

        UUID alice = UUID.fromString("00000000-0000-0000-0000-00000000a11c");
        UUID bob = UUID.fromString("00000000-0000-0000-0000-00000000b0b0");

        testContentFreezePersistenceMutationAndEscaping(root.resolve("t1-freeze"));
        testContentTamperInvalidEncodingAndSizeBounds(root.resolve("t2-tamper"));
        testLegacyFixtureCompatibilityAndEra1SigContract(root.resolve("t3-legacy-sig"));
        testHybridMixedMedicalAndKillsExactSettlement(root.resolve("t4-mixed"), alice, bob);
        testHybrid3MedicineOnlyAnd16KillsOnly(root.resolve("t5-lanes"), alice, bob);
        testHybridDedupAndNoGenericBypass(root.resolve("t6-dedup-bypass"), alice, bob);
        testHybridPendingPausedStaleUncertainAndFaultRecovery(root.resolve("t7-pending-fault"), alice, bob);

        System.out.println("SEASON_ERA1_BRIDGE_TEST PASS=" + pass);
    }

    // ------------------------------------------------------------------
    // 1. Core Content Freeze: persistence, escaping, mutation rejection, cold reload
    // ------------------------------------------------------------------
    private static void testContentFreezePersistenceMutationAndEscaping(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path ledgerPath = dir.resolve("season-freeze.ledger");

        String basePayload = "{\n"
                + "  \"chapterCode\": \"era1_c1_camp_foothold\",\n"
                + "  \"npc\": {\"name\": \"幸存者联络员|主枢纽\", \"world\": \"world\", \"x\": 12.5, \"y\": 64.0, \"z\": -8.5},\n"
                + "  \"materials\": [\"TORCH\", \"OAK_FENCE\"],\n"
                + "  \"filters\": {\"requirePlayerDamage\": true, \"disallowCoordCouponShortcut\": true},\n"
                + "  \"rewards\": {\"tier10\": [\"TPA_COOLDOWN_COUPON:1\"], \"memento\": \"MEMENTO_CAMP_BANNER\"}\n"
                + "}";

        FrozenChapterRules c1Core = simpleChapter("season-bridge", 1, List.of());
        FrozenChapterRules c1Bound = c1Core.withContentBindingUtf8("era1_p3_b1_candidate", "era1-chapter-json/v1", basePayload);

        check(c1Bound.hasContentBinding(), "c1 has content binding");
        ChapterContentBinding b0 = c1Bound.contentBindingOpt().orElseThrow();
        check(b0.canonicalPayloadUtf8().equals(basePayload), "payload utf8 preserved");
        check(!b0.canonicalPayloadBase64().contains("\n") && !b0.canonicalPayloadBase64().contains("|"),
                "base64 safe for CanonicalKV without raw newline or pipe");
        String expectedContentHash = DurableCanonicalStore.sha256Hex(basePayload.getBytes(StandardCharsets.UTF_8));
        String expectedCombined = DurableCanonicalStore.sha256Hex(
                (c1Core.rulesHash() + "|" + expectedContentHash).getBytes(StandardCharsets.UTF_8));
        check(b0.contentHash().equals(expectedContentHash), "contentHash matches SHA-256(payload)");
        check(b0.combinedBindingHash().equals(expectedCombined), "combinedBindingHash matches SHA-256(rulesHash|contentHash)");
        check(c1Bound.effectiveBindingHash().equals(expectedCombined), "effectiveBindingHash uses combinedBindingHash");

        // Defensive copy immutability check
        byte[] copy = b0.canonicalPayloadBytes();
        copy[0] = 'X';
        check(b0.canonicalPayloadUtf8().equals(basePayload), "defensive copy prevents mutation");

        try (SeasonLedger sl = SeasonLedger.createNew(ledgerPath, "season-bridge", c1Bound)) {
            check(sl.hasFrozenContentBinding(1), "ledger reports frozen content binding");
            check(sl.frozenContentBinding(1).orElseThrow().equals(b0), "ledger exposes exact binding");

            // Duplicate openChapter with identical rules & binding succeeds idempotently
            sl.openChapter(c1Bound);
            pass++;

            // Mutate material, coord, filter, typed reward, manifestVersion (core rulesHash IDENTICAL!)
            String[] mutatedPayloads = {
                    basePayload.replace("TORCH", "LANTERN"),
                    basePayload.replace("12.5", "13.5"),
                    basePayload.replace("\"requirePlayerDamage\": true", "\"requirePlayerDamage\": false"),
                    basePayload.replace("TPA_COOLDOWN_COUPON:1", "TPA_COOLDOWN_COUPON:2")
            };
            for (int i = 0; i < mutatedPayloads.length; i++) {
                FrozenChapterRules mutated = c1Core.withContentBindingUtf8(
                        "era1_p3_b1_candidate", "era1-chapter-json/v1", mutatedPayloads[i]);
                check(mutated.rulesHash().equals(c1Bound.rulesHash()), "core rulesHash unchanged on metadata mutation " + i);
                check(!mutated.effectiveBindingHash().equals(c1Bound.effectiveBindingHash()),
                        "combinedBindingHash changed on metadata mutation " + i);
                expectThrows(IllegalStateException.class, () -> sl.openChapter(mutated),
                        "reopen with mutated content binding rejected " + i);
            }

            // Mutating manifestVersion alone must also be rejected
            FrozenChapterRules diffManifest = c1Core.withContentBindingUtf8(
                    "era1_p3_b2_candidate", "era1-chapter-json/v1", basePayload);
            expectThrows(IllegalStateException.class, () -> sl.openChapter(diffManifest),
                    "reopen with different manifestVersion rejected");

            // Stripping content binding on already-bound chapter must be rejected
            expectThrows(IllegalStateException.class, () -> sl.openChapter(c1Core),
                    "reopen stripping content binding rejected");
        }

        // Cold reload without any external config recovers exact validated frozen content
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, "season-bridge")) {
            check(reopened.hasFrozenContentBinding(1), "reopened has content binding");
            ChapterContentBinding restored = reopened.frozenContentBinding(1).orElseThrow();
            check(restored.equals(b0), "reopened binding equals original");
            check(restored.canonicalPayloadUtf8().equals(basePayload), "reopened utf8 payload exact match");
            check(restored.combinedBindingHash().equals(expectedCombined), "reopened combinedBindingHash exact match");
        }
    }

    // ------------------------------------------------------------------
    // 2. Content Binding Tamper, Invalid Encoding, and Max-Size Bounds
    // ------------------------------------------------------------------
    private static void testContentTamperInvalidEncodingAndSizeBounds(Path dir) throws Exception {
        Files.createDirectories(dir);
        FrozenChapterRules c1Core = simpleChapter("season-tamper", 1, List.of());

        // Construction bounds: empty, oversized, NUL byte, invalid UTF-8
        expectThrows(IllegalArgumentException.class,
                () -> c1Core.withContentBinding("m1", "era1-chapter-json/v1", new byte[0]),
                "empty payload rejected");
        expectThrows(IllegalArgumentException.class,
                () -> c1Core.withContentBinding("m1", "era1-chapter-json/v1", new byte[MAX_CHAPTER_CONTENT_BYTES + 1]),
                "oversized payload (>64 KiB) rejected");
        expectThrows(IllegalArgumentException.class,
                () -> c1Core.withContentBinding("m1", "era1-chapter-json/v1", new byte[]{'a', 0, 'b'}),
                "NUL byte rejected");
        expectThrows(IllegalArgumentException.class,
                () -> c1Core.withContentBinding("m1", "era1-chapter-json/v1", new byte[]{(byte) 0xFF, (byte) 0xFE}),
                "invalid UTF-8 rejected");

        // Exact max size (65,536 bytes) succeeds
        byte[] maxOk = new byte[MAX_CHAPTER_CONTENT_BYTES];
        Arrays.fill(maxOk, (byte) 'a');
        FrozenChapterRules maxBound = c1Core.withContentBinding("m1", "era1-chapter-json/v1", maxOk);
        check(maxBound.contentBindingOpt().orElseThrow().payloadByteLength() == MAX_CHAPTER_CONTENT_BYTES,
                "exact 64 KiB payload accepted");

        String payload = "{\"goal\":\"c1_torch\",\"material\":\"TORCH\"}";
        FrozenChapterRules validBound = c1Core.withContentBindingUtf8("m1", "era1-chapter-json/v1", payload);

        // Tamper case A: mutate payloadB64 while keeping old sha256/bindingHash
        Path pA = dir.resolve("tamper-payload.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(pA, "season-tamper", validBound)) { /* created */ }
        String altB64 = Base64.getEncoder().encodeToString("{\"goal\":\"c1_torch\",\"material\":\"LANTERN\"}".getBytes(StandardCharsets.UTF_8));
        rewriteLedgerWithTamper(pA, body -> body.replace(
                "K|chapter.1.content.payloadB64|" + validBound.contentBinding().canonicalPayloadBase64(),
                "K|chapter.1.content.payloadB64|" + altB64));
        expectThrows(DurableCanonicalStore.StoreException.class,
                () -> SeasonLedger.openExisting(pA, "season-tamper"),
                "tampered payloadB64 fails openExisting as CORRUPT");

        // Tamper case B: mutate combinedBindingHash
        Path pB = dir.resolve("tamper-binding-hash.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(pB, "season-tamper", validBound)) { /* created */ }
        rewriteLedgerWithTamper(pB, body -> body.replace(
                "K|chapter.1.content.bindingHash|" + validBound.contentBinding().combinedBindingHash(),
                "K|chapter.1.content.bindingHash|" + "0".repeat(64)));
        expectThrows(DurableCanonicalStore.StoreException.class,
                () -> SeasonLedger.openExisting(pB, "season-tamper"),
                "tampered bindingHash fails openExisting as CORRUPT");

        // Tamper case C: invalid Base64 encoding
        Path pC = dir.resolve("tamper-bad-b64.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(pC, "season-tamper", validBound)) { /* created */ }
        rewriteLedgerWithTamper(pC, body -> body.replace(
                "K|chapter.1.content.payloadB64|" + validBound.contentBinding().canonicalPayloadBase64(),
                "K|chapter.1.content.payloadB64|!!!not-base64!!!"));
        expectThrows(DurableCanonicalStore.StoreException.class,
                () -> SeasonLedger.openExisting(pC, "season-tamper"),
                "invalid Base64 encoding fails openExisting as CORRUPT");

        // Tamper case D: partial binding (missing content.sha256)
        Path pD = dir.resolve("tamper-partial.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(pD, "season-tamper", validBound)) { /* created */ }
        rewriteLedgerWithTamper(pD, body -> {
            String[] lines = body.split("\n", -1);
            StringBuilder sb = new StringBuilder();
            int kept = 0;
            for (int i = 2; i < lines.length - 1; i++) {
                if (lines[i].startsWith("K|chapter.1.content.sha256|")) continue;
                sb.append(lines[i]).append('\n');
                kept++;
            }
            return lines[0] + "\nentries|" + kept + "\n" + sb;
        });
        expectThrows(DurableCanonicalStore.StoreException.class,
                () -> SeasonLedger.openExisting(pD, "season-tamper"),
                "partial content binding fails openExisting as CORRUPT");
    }

    // ------------------------------------------------------------------
    // 3. Legacy Fixture Compatibility & 13-era1-adapter Signature Contract
    // ------------------------------------------------------------------
    private static void testLegacyFixtureCompatibilityAndEra1SigContract(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path legacyPath = dir.resolve("legacy-nobinding.ledger");
        FrozenChapterRules legacyC1 = simpleChapter("season-legacy", 1, List.of());
        check(!legacyC1.hasContentBinding(), "legacy C1 has no content binding");
        check(legacyC1.effectiveBindingHash().equals(legacyC1.rulesHash()), "legacy effectiveBindingHash == rulesHash");

        try (SeasonLedger sl = SeasonLedger.createNew(legacyPath, "season-legacy", legacyC1)) {
            check(!sl.hasFrozenContentBinding(1), "legacy ledger has no binding");
            sl.openChapter(legacyC1); // duplicate without binding succeeds
            pass++;
            // Attempting to attach binding to already-open legacy chapter is rejected
            FrozenChapterRules boundC1 = legacyC1.withContentBindingUtf8("m1", "era1-chapter-json/v1", "{\"a\":1}");
            expectThrows(IllegalStateException.class, () -> sl.openChapter(boundC1),
                    "cannot retroactively attach binding to already-open legacy chapter");
        }
        String rawBody = DurableCanonicalStore.readBodyReadOnly(legacyPath);
        check(!rawBody.contains("chapter.1.content."), "legacy ledger contains no content.* keys");

        try (SeasonLedger reopened = SeasonLedger.openExisting(legacyPath, "season-legacy")) {
            check(!reopened.hasFrozenContentBinding(1), "reopened legacy chapter remains unbound");
        }

        // Verify 13-era1-adapter SIG|v1|... contract produces bit-identical contentHash & combinedBindingHash
        String era1SigString = "SIG|v1|season=season-legacy|schema=1|manifest=era1_p3_b1_candidate|ch=1|code=era1_c1_camp_foothold";
        FrozenChapterRules sigBound = legacyC1.withContentBindingUtf8(
                "era1_p3_b1_candidate", "era1-canonical-sig/v1", era1SigString);
        String expected13ContentSig = DurableCanonicalStore.sha256Hex(era1SigString.getBytes(StandardCharsets.UTF_8));
        String expected13Combined = DurableCanonicalStore.sha256Hex(
                (legacyC1.rulesHash() + "|" + expected13ContentSig).getBytes(StandardCharsets.UTF_8));
        check(sigBound.contentBinding().contentHash().equals(expected13ContentSig),
                "era1-canonical-sig/v1 contentHash matches 13 Era1Compiler.computeContentSignature");
        check(sigBound.contentBinding().combinedBindingHash().equals(expected13Combined),
                "era1-canonical-sig/v1 combinedBindingHash matches 13 Era1Compiler.combinedBindingHash");
    }

    // ------------------------------------------------------------------
    // 4. C3 Hybrid Rescue: 1 medical (16) + 10 kills (30) + 11th truncated (2) = 48 & exact 40/100 settlement
    // ------------------------------------------------------------------
    private static void testHybridMixedMedicalAndKillsExactSettlement(Path dir, UUID alice, UUID bob) throws Exception {
        Files.createDirectories(dir);
        // GoalSpec validation
        expectThrows(IllegalArgumentException.class,
                () -> new GoalSpec("bad_hybrid", 3, true, HYBRID_RESCUE_KIND, 40, 40),
                "hybrid_rescue target != 48 rejected");
        GoalSpec validHybrid = new GoalSpec("c3_rescue_group", 3, true, HYBRID_RESCUE_KIND, 48, 40);
        check(validHybrid.isHybridGoal() && !validHybrid.requiresSideEffectTx() && !validHybrid.isObservationOnly(),
                "hybrid GoalSpec classification exact");

        Path ledgerPath = dir.resolve("c3-mixed.ledger");
        FrozenChapterRules c1 = simpleChapter("season-c3", 1, List.of());
        FrozenChapterRules c2 = simpleChapter("season-c3", 2, List.of(1));
        FrozenChapterRules c3 = c3HybridChapter("season-c3", "{\"ch\":3,\"hybrid\":\"c3_rescue_group\"}");

        try (SeasonLedger sl = SeasonLedger.createNew(ledgerPath, "season-c3", c1)) {
            completeSimpleChapter(sl, 1, alice);
            sl.openChapter(c2);
            completeSimpleChapter(sl, 2, alice);
            sl.openChapter(c3);
            advanceC3ToStage3(sl, alice);

            // 1 medical (+16) by Alice
            PendingHybridMedicalTx medTx = sl.reserveHybridMedicalTx(
                    "c3-med-1", 3, "c3_rescue_group", alice, "antibiotics").orElseThrow();
            check(medTx.amount() == 16 && medTx.medicineId().equals("antibiotics"), "medical reserved +16");
            check(sl.resolveHybridMedicalTx("c3-med-1", true), "medical resolved");
            check(sl.goalCount(3, "c3_rescue_group") == 16, "count == 16 after 1 medical");

            // 10 kills (+30) by Bob
            for (int i = 1; i <= 10; i++) {
                int acc = sl.creditHybridKill(3, "c3_rescue_group", bob, "c3-kill-" + i, "xapocalypse:runner");
                check(acc == 3, "kill " + i + " credited +3");
            }
            check(sl.goalCount(3, "c3_rescue_group") == 46, "count == 46 after 1 med + 10 kills");

            // 11th kill truncated to +2 (exact 48)
            int acc11 = sl.creditHybridKill(3, "c3_rescue_group", bob, "c3-kill-11", "xapocalypse:walker");
            check(acc11 == 2, "11th kill truncated to +2");
            check(sl.goalCount(3, "c3_rescue_group") == 48, "count capped exactly at 48");
            check(sl.currentActiveStage(3) == 4, "stage advanced to 4 once c3_rescue_group hit 48");

            // 12th kill & extra medical both rejected (0 / empty)
            check(sl.creditHybridKill(3, "c3_rescue_group", bob, "c3-kill-12", "xapocalypse:walker") == 0,
                    "12th kill after cap returns 0");
            check(sl.reserveHybridMedicalTx("c3-med-extra", 3, "c3_rescue_group", alice, "bandage").isEmpty(),
                    "extra medical after cap returns empty");

            // Complete stage 4 (20 pts by Alice) -> atomic chapter completion & exact 40/100 settlement
            check(sl.creditObservation(3, "c3_verify_triage", alice, "c3-verify-1", 1) == 1, "stage 4 done");
            check(sl.isChapterCompleted(3), "C3 completed");

            // Verify exact pool conservation and zero duplicate receipts
            Map<String, Integer> alicePool = sl.receiptItems(3, alice);
            Map<String, Integer> bobPool = sl.receiptItems(3, bob);
            check(sl.receiptStatus(3, alice) == ReceiptStatus.AVAILABLE, "alice receipt available");
            check(sl.receiptStatus(3, bob) == ReceiptStatus.AVAILABLE, "bob receipt available");
            for (var e : c3.sharedPool().entrySet()) {
                int sum = alicePool.getOrDefault(e.getKey(), 0) + bobPool.getOrDefault(e.getKey(), 0);
                check(sum == e.getValue(), "sharedPool conserved for " + e.getKey());
            }
            // Alice: 60 + 40*(16/48) = 73.333333%, Bob: 40*(32/48) = 26.666667%
            // For IRON_INGOT=30: Alice=22 (exact 30*220/300=22), Bob=8 (exact 30*80/300=8)
            check(alicePool.get("IRON_INGOT") == 22 && bobPool.get("IRON_INGOT") == 8,
                    "exact 40/100 rational share (Alice=22, Bob=8 out of 30 IRON_INGOT)");

            // Verify single receipt per player and no double settlement
            long c3Receipts = sl.allPersistedReceipts().stream().filter(r -> r.chapterId() == 3).count();
            check(c3Receipts == 2, "exactly 2 receipts for C3 (Alice & Bob), no duplicate award");
        }
    }

    // ------------------------------------------------------------------
    // 5. C3 Hybrid: 3 Medicine Only (16*3=48) & 16 Kills Only (3*16=48)
    // ------------------------------------------------------------------
    private static void testHybrid3MedicineOnlyAnd16KillsOnly(Path dir, UUID alice, UUID bob) throws Exception {
        Files.createDirectories(dir);

        // 5a: 3 medicine only
        Path pMed = dir.resolve("c3-med-only.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(pMed, "season-med", simpleChapter("season-med", 1, List.of()))) {
            completeSimpleChapter(sl, 1, alice);
            sl.openChapter(simpleChapter("season-med", 2, List.of(1)));
            completeSimpleChapter(sl, 2, alice);
            sl.openChapter(c3HybridChapter("season-med", null));
            advanceC3ToStage3(sl, alice);

            String[] meds = {"bandage", "antibiotics", "z_antidote"};
            for (int i = 0; i < 3; i++) {
                PendingHybridMedicalTx tx = sl.reserveHybridMedicalTx(
                        "med-only-" + i, 3, "c3_rescue_group", bob, meds[i]).orElseThrow();
                check(tx.amount() == 16, "med " + i + " amount 16");
                check(sl.resolveHybridMedicalTx(tx.txId(), true), "med " + i + " resolved");
            }
            check(sl.goalCount(3, "c3_rescue_group") == 48, "3 medicine == 48");
            check(sl.reserveHybridMedicalTx("med-only-4", 3, "c3_rescue_group", bob, "bandage").isEmpty(),
                    "4th medicine rejected");
            check(sl.creditObservation(3, "c3_verify_triage", alice, "med-only-s4", 1) == 1, "s4 done");
            check(sl.isChapterCompleted(3), "C3 completed via 3 medicine");
            // Bob has exact 40/100 -> 40% of 30 IRON_INGOT = 12, Alice has 60% = 18
            check(sl.receiptItems(3, bob).get("IRON_INGOT") == 12 && sl.receiptItems(3, alice).get("IRON_INGOT") == 18,
                    "3-medicine-only exact 40/100 settlement");
        }

        // 5b: 16 kills only
        Path pKill = dir.resolve("c3-kill-only.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(pKill, "season-kill", simpleChapter("season-kill", 1, List.of()))) {
            completeSimpleChapter(sl, 1, alice);
            sl.openChapter(simpleChapter("season-kill", 2, List.of(1)));
            completeSimpleChapter(sl, 2, alice);
            sl.openChapter(c3HybridChapter("season-kill", null));
            advanceC3ToStage3(sl, alice);

            for (int i = 1; i <= 16; i++) {
                check(sl.creditHybridKill(3, "c3_rescue_group", bob, "kill-only-" + i, "zombie") == 3,
                        "kill-only " + i + " == 3");
            }
            check(sl.goalCount(3, "c3_rescue_group") == 48, "16 kills == 48");
            check(sl.creditHybridKill(3, "c3_rescue_group", bob, "kill-only-17", "zombie") == 0,
                    "17th kill rejected");
            check(sl.creditObservation(3, "c3_verify_triage", alice, "kill-only-s4", 1) == 1, "s4 done");
            check(sl.isChapterCompleted(3), "C3 completed via 16 kills");
            check(sl.receiptItems(3, bob).get("IRON_INGOT") == 12 && sl.receiptItems(3, alice).get("IRON_INGOT") == 18,
                    "16-kills-only exact 40/100 settlement");
        }
    }

    // ------------------------------------------------------------------
    // 6. Global Dedup Across Lanes/Goals/Chapters & No Generic Path Bypass
    // ------------------------------------------------------------------
    private static void testHybridDedupAndNoGenericBypass(Path dir, UUID alice, UUID bob) throws Exception {
        Files.createDirectories(dir);
        Path ledgerPath = dir.resolve("c3-dedup.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(ledgerPath, "season-dedup", simpleChapter("season-dedup", 1, List.of()))) {
            completeSimpleChapter(sl, 1, alice);
            sl.openChapter(simpleChapter("season-dedup", 2, List.of(1)));
            completeSimpleChapter(sl, 2, alice);
            sl.openChapter(c3HybridChapter("season-dedup", null));
            advanceC3ToStage3(sl, alice);

            // Cross-chapter dedup: event ID already used in C1 ("ev-c1-visit") rejected in BOTH hybrid lanes
            check(sl.reserveHybridMedicalTx("ev-c1-visit", 3, "c3_rescue_group", alice, "bandage").isEmpty(),
                    "cross-chapter eventId rejected in hybrid medical");
            check(sl.creditHybridKill(3, "c3_rescue_group", bob, "ev-c1-visit", "zombie") == 0,
                    "cross-chapter eventId rejected in hybrid kill");

            // Cross-lane dedup: medical -> kill
            PendingHybridMedicalTx m1 = sl.reserveHybridMedicalTx("shared-ev-1", 3, "c3_rescue_group", alice, "bandage").orElseThrow();
            check(sl.resolveHybridMedicalTx(m1.txId(), true), "m1 resolved");
            check(sl.creditHybridKill(3, "c3_rescue_group", bob, "shared-ev-1", "zombie") == 0,
                    "medical eventId rejected in kill lane");
            check(sl.reserveHybridMedicalTx("shared-ev-1", 3, "c3_rescue_group", bob, "antibiotics").isEmpty(),
                    "medical eventId rejected on medical replay");

            // Cross-lane dedup: kill -> medical & cross-goal dedup (kill -> optional goal)
            check(sl.creditHybridKill(3, "c3_rescue_group", bob, "shared-ev-2", "zombie") == 3, "kill accepted");
            check(sl.reserveHybridMedicalTx("shared-ev-2", 3, "c3_rescue_group", alice, "z_antidote").isEmpty(),
                    "kill eventId rejected in medical lane");
            check(sl.creditObservation(3, "c3_opt_sample", bob, "shared-ev-2", 1) == 0,
                    "hybrid kill eventId rejected in sibling goal");

            // In-batch duplicate dedup
            int batchAcc = sl.creditHybridKillBatch(List.of(
                    new HybridKillCredit(3, "c3_rescue_group", bob, "batch-dup-1", "zombie"),
                    new HybridKillCredit(3, "c3_rescue_group", bob, "batch-dup-1", "zombie")
            ));
            check(batchAcc == 3, "duplicate rawEventId in same batch counted once");

            // Generic path bypasses strictly rejected
            expectThrows(IllegalArgumentException.class,
                    () -> sl.creditObservation(3, "c3_rescue_group", alice, "bypass-obs", 48),
                    "creditObservation cannot bypass hybrid goal");
            expectThrows(IllegalArgumentException.class,
                    () -> sl.creditBatch(List.of(new EventCredit(3, "c3_rescue_group", alice, "bypass-batch", 16))),
                    "creditBatch cannot bypass hybrid goal");
            expectThrows(IllegalArgumentException.class,
                    () -> sl.reserveDonationTx("bypass-don", 3, "c3_rescue_group", alice, 48),
                    "reserveDonationTx cannot bypass hybrid goal");

            // Hybrid APIs cannot target non-hybrid goals
            expectThrows(IllegalArgumentException.class,
                    () -> sl.reserveHybridMedicalTx("wrong-target-1", 3, "c3_opt_sample", alice, "bandage"),
                    "reserveHybridMedicalTx rejects non-hybrid goal");
            expectThrows(IllegalArgumentException.class,
                    () -> sl.creditHybridKill(3, "c3_opt_sample", bob, "wrong-target-2", "zombie"),
                    "creditHybridKill rejects non-hybrid goal");

            // Source-specific ID validation
            expectThrows(IllegalArgumentException.class,
                    () -> sl.reserveHybridMedicalTx("bad-med-1", 3, "c3_rescue_group", alice, "golden_apple"),
                    "unknown medicineId rejected");
            expectThrows(IllegalArgumentException.class,
                    () -> sl.creditHybridKill(3, "c3_rescue_group", bob, "bad-kill-1", "fall"),
                    "automated death killSourceId rejected");
            expectThrows(IllegalArgumentException.class,
                    () -> sl.creditHybridKill(3, "c3_rescue_group", bob, "bad-kill-2", "defense_event"),
                    "defense_event killSourceId rejected");
            expectThrows(IllegalArgumentException.class,
                    () -> sl.creditHybridKill(3, "c3_rescue_group", bob, "bad-kill-3", "bandage"),
                    "medicineId as killSourceId rejected");
        }
    }

    // ------------------------------------------------------------------
    // 7. Pending / Paused / Stale / No-Effect / Uncertain Cold Reload / Fault Injection
    // ------------------------------------------------------------------
    private static void testHybridPendingPausedStaleUncertainAndFaultRecovery(Path dir, UUID alice, UUID bob) throws Exception {
        Files.createDirectories(dir);
        Path ledgerPath = dir.resolve("c3-pending-fault.ledger");

        try (SeasonLedger sl = SeasonLedger.createNew(ledgerPath, "season-pf", simpleChapter("season-pf", 1, List.of()))) {
            completeSimpleChapter(sl, 1, alice);
            sl.openChapter(simpleChapter("season-pf", 2, List.of(1)));
            completeSimpleChapter(sl, 2, alice);
            sl.openChapter(c3HybridChapter("season-pf", "{\"ch\":3,\"faultTest\":true}"));

            // Stage closed (stage 1 active, hybrid goal is stage 3)
            check(sl.reserveHybridMedicalTx("early-med", 3, "c3_rescue_group", alice, "bandage").isEmpty(),
                    "hybrid medical denied when stage closed");
            check(sl.creditHybridKill(3, "c3_rescue_group", bob, "early-kill", "zombie") == 0,
                    "hybrid kill denied when stage closed");

            // Advance to stage 3
            advanceC3ToStage3(sl, alice);

            // Paused denies both hybrid lanes
            sl.setPaused(true);
            check(sl.reserveHybridMedicalTx("paused-med", 3, "c3_rescue_group", alice, "bandage").isEmpty(),
                    "hybrid medical denied when paused");
            check(sl.creditHybridKill(3, "c3_rescue_group", bob, "paused-kill", "zombie") == 0,
                    "hybrid kill denied when paused");
            sl.setPaused(false);

            // Confirmed no-effect releases pending without credit
            PendingHybridMedicalTx noEff = sl.reserveHybridMedicalTx("med-noeff", 3, "c3_rescue_group", alice, "bandage").orElseThrow();
            check(sl.pendingHybridMedicalTx().isPresent(), "pending hybrid tx visible");
            check(sl.pendingDonationTx().isEmpty(), "pending donation tx empty while hybrid pending");
            // While pending: second medical, kill, stale resolve, generic resolveDonationTx all blocked/rejected
            check(sl.reserveHybridMedicalTx("med-concurrent", 3, "c3_rescue_group", bob, "antibiotics").isEmpty(),
                    "concurrent medical denied while pending");
            check(sl.creditHybridKill(3, "c3_rescue_group", bob, "kill-while-pending", "zombie") == 0,
                    "kill denied while hybrid medical pending");
            check(!sl.resolveHybridMedicalTx("stale-tx-id", true), "stale txId resolve returns false");
            expectThrows(IllegalArgumentException.class,
                    () -> sl.resolveDonationTx(noEff.txId(), true),
                    "generic resolveDonationTx cannot resolve hybrid medical tx");
            check(sl.resolveHybridMedicalTx(noEff.txId(), false), "confirmed no-effect released");
            check(sl.pendingHybridMedicalTx().isEmpty(), "pending cleared after no-effect");
            check(sl.goalCount(3, "c3_rescue_group") == 0, "no-effect credited 0");

            // Uncertain outcome remains pending across cold reload
            PendingHybridMedicalTx uncertain = sl.reserveHybridMedicalTx("med-uncertain", 3, "c3_rescue_group", alice, "z_antidote").orElseThrow();
            check(uncertain.amount() == 16, "uncertain tx reserved +16");
        }

        // Cold reload with uncertain pending hybrid tx still intact
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, "season-pf")) {
            PendingHybridMedicalTx restored = reopened.pendingHybridMedicalTx().orElseThrow();
            check(restored.txId().equals("med-uncertain") && restored.medicineId().equals("z_antidote"),
                    "uncertain hybrid medical tx persisted across cold reload");
            check(reopened.creditHybridKill(3, "c3_rescue_group", bob, "kill-still-blocked", "zombie") == 0,
                    "gameplay remains blocked after reload until reconciled");
            check(reopened.resolveHybridMedicalTx("med-uncertain", true), "reconciled after reload");
            check(reopened.goalCount(3, "c3_rescue_group") == 16, "count == 16 after reconciliation");
            check(reopened.hasFrozenContentBinding(3), "C3 frozen content survived reload");

            // Fault BEFORE atomic move on creditHybridKill -> state unchanged, sticky fault
            reopened.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    throw new IOException("injected pre-move failure");
                }
            });
            expectThrows(DurableCanonicalStore.StoreFaultException.class,
                    () -> reopened.creditHybridKill(3, "c3_rescue_group", bob, "kill-premove-fail", "zombie"),
                    "fault before atomic move throws StoreFaultException");
            check(reopened.goalCount(3, "c3_rescue_group") == 16, "in-memory count unchanged on pre-move fault");
        }

        // Cold reload after pre-move fault -> disk untouched, event can now succeed
        try (SeasonLedger afterPreFault = SeasonLedger.openExisting(ledgerPath, "season-pf")) {
            check(afterPreFault.goalCount(3, "c3_rescue_group") == 16, "disk count unchanged after pre-move fault");

            // Fault AFTER atomic move before dir sync -> disk has durable write, sticky fault in memory
            afterPreFault.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.AFTER_ATOMIC_MOVE_BEFORE_DIR_SYNC) {
                    throw new IOException("injected post-move dir-sync failure");
                }
            });
            expectThrows(DurableCanonicalStore.StoreFaultException.class,
                    () -> afterPreFault.creditHybridKill(3, "c3_rescue_group", bob, "kill-postmove-ok", "zombie"),
                    "fault after atomic move throws StoreFaultException");
        }

        // Cold reload after post-move fault -> durable +3 credit recovered with dedup intact
        try (SeasonLedger afterPostFault = SeasonLedger.openExisting(ledgerPath, "season-pf")) {
            check(afterPostFault.goalCount(3, "c3_rescue_group") == 19,
                    "durable +3 credit recovered after post-move dir-sync fault");
            check(afterPostFault.creditHybridKill(3, "c3_rescue_group", bob, "kill-postmove-ok", "zombie") == 0,
                    "recovered eventId deduplicated after reload");
        }
    }
}
