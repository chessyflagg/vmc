package io.wasteland.progression;

import io.wasteland.progression.season.*;
import io.wasteland.progression.season.LegacyFormatReader.LegacyFormatException;
import io.wasteland.progression.season.SeasonEraTransitionAdapter.FileDifficultyFixture;
import io.wasteland.progression.season.SeasonEraTransitionAdapter.TransitionOutcomeCode;
import io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.ClaimOutcomeCode;
import io.wasteland.progression.season.UnifiedRewardCatalog.EntryResolution;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * P3-A Batch 4 targeted verification suite:
 * 1. Separate QA-only mutation gate (marker + 25579 + exact loopback + active + mutations) & whitelist.
 * 2. Hardened LegacyFormatReader (duplicate player-in-chapter & invalid EMPTY row fail-closed).
 * 3. LegacyClaimOverlay immutable locked choice & delivery across manual reconcile & cold restart.
 * 4. Coordinator never reports success on failed durable reconcile (disk fault -> RECONCILE_FAILED_IN_FLIGHT).
 * 5. Batch 4 QA_P3_Warp1/2 rich fixture (ordinary items, DONE, unresolved banner, locked choice, short tokens, no XP/custom silent convert).
 * 6. SeasonEraTransitionAdapter against QA-only FileDifficultyFixture (4 eras -> era 4 no 5th difficulty, apply/verify fault, APPLYING restart recovery, reconcile confirm/abort).
 * 7. NativeSeasonRewardService material validation boundaries.
 */
public final class SeasonBatch4NativeTest {

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static final UUID WARP1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID WARP2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID ALICE = QaSeasonFixtureBuilder.SYNTH_ALICE;

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Path.of(args[0]);
        Files.createDirectories(tmpRoot);

        testQaMutationGateAndWhitelist(tmpRoot.resolve("b4-gate"));
        testLegacyParserDuplicatePlayerAndInvalidEmptyRejected(tmpRoot.resolve("b4-parser"));
        testOverlayImmutableChoiceDeliveryAcrossReconcileAndRestart(tmpRoot.resolve("b4-overlay-immut"));
        testCoordinatorFailedReconcileNeverReportsSuccess(tmpRoot.resolve("b4-reconcile-fail"));
        testBatch4FixtureTokensLockedChoiceAndCustomKeyFailClosed(tmpRoot.resolve("b4-fixture-tokens"));
        testSeasonEraTransitionAdapterAndDifficultyFixture(tmpRoot.resolve("b4-era-adapter"));
        testNativeMaterialValidatorBoundaries();
        testExactP2aMemorialBannerSeparationAndOverflowSafeSlotMath(tmpRoot.resolve("b4-p2a-memorial-slots"));

        System.out.println("P3A_BATCH4_NATIVE_TESTS_OK assertions=" + assertions);
    }

    // 1. Separate QA-only mutation gate & synthetic whitelist
    private static void testQaMutationGateAndWhitelist(Path dir) throws Exception {
        Path serverRoot = dir.resolve("qa-server");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        check(SeasonPluginGate.isQaMutationsAuthorized(serverRoot, 25579, "127.0.0.1", true, true),
                "all 5 gates with 127.0.0.1 authorized");
        check(SeasonPluginGate.isQaMutationsAuthorized(serverRoot, 25579, "localhost", true, true),
                "all 5 gates with localhost authorized");
        check(SeasonPluginGate.isQaMutationsAuthorized(serverRoot, 25579, "::1", true, true),
                "all 5 gates with ::1 authorized");

        // Default read-only (qa-season-mutations=false) MUST refuse mutations
        check(!SeasonPluginGate.isQaMutationsAuthorized(serverRoot, 25579, "127.0.0.1", true, false),
                "mutations=false refuses mutations");
        check(!SeasonPluginGate.isQaMutationsAuthorized(serverRoot, 25579, "127.0.0.1", false, true),
                "active=false refuses mutations");
        // Non-loopback or empty bind MUST refuse mutations
        for (String badIp : List.of("", "0.0.0.0", "192.168.1.10", "10.0.0.1")) {
            check(!SeasonPluginGate.isQaMutationsAuthorized(serverRoot, 25579, badIp, true, true),
                    "non-loopback IP '" + badIp + "' refused");
        }
        check(!SeasonPluginGate.isQaMutationsAuthorized(serverRoot, 25565, "127.0.0.1", true, true),
                "prod port 25565 refused");

        // Whitelist strictly limited to QA_P3_Warp1 & QA_P3_Warp2
        check(SeasonPluginGate.isQaMutationWhitelistedPlayer(WARP1), "QA_P3_Warp1 whitelisted");
        check(SeasonPluginGate.isQaMutationWhitelistedPlayer(WARP2), "QA_P3_Warp2 whitelisted");
        check(!SeasonPluginGate.isQaMutationWhitelistedPlayer(ALICE), "SYNTH_ALICE not in QA claim whitelist");
        check(!SeasonPluginGate.isQaMutationWhitelistedPlayer(UUID.randomUUID()), "random UUID not whitelisted");
        check(!SeasonPluginGate.isQaMutationWhitelistedPlayer(null), "null UUID not whitelisted");
    }

    // 2. Duplicate player row in P2A chapter & invalid EMPTY row fail closed
    private static void testLegacyParserDuplicatePlayerAndInvalidEmptyRejected(Path dir) throws Exception {
        Files.createDirectories(dir);
        String dummyHash = "a".repeat(64);
        String b64Eng = Base64.getEncoder().encodeToString("Engineering".getBytes(StandardCharsets.UTF_8));
        String b64Eq = Base64.getEncoder().encodeToString("Equipment".getBytes(StandardCharsets.UTF_8));
        String b64Mem = Base64.getEncoder().encodeToString("Memorial".getBytes(StandardCharsets.UTF_8));

        String dupPlayerBody = "P2A-RECEIPT-LEDGER|1\n"
                + "chapters|1\n"
                + "C|1|" + dummyHash + "|" + dummyHash + "|" + dummyHash + "|0|1|2\n"
                + "T|IRON_INGOT|12\n"
                + "P|" + WARP1 + "|50|1|50.0000000000|STANDARD|0|IRON_INGOT:6|IRON_INGOT:6|AVAILABLE|-|-\n"
                + "O|STANDARD|engineering|" + b64Eng + "|TORCH:8\n"
                + "O|STANDARD|equipment|" + b64Eq + "|IRON_PICKAXE:1\n"
                + "O|STANDARD|memorial|" + b64Mem + "|WHITE_BANNER:1\n"
                + "P|" + WARP1 + "|50|1|50.0000000000|STANDARD|0|IRON_INGOT:6|IRON_INGOT:6|AVAILABLE|-|-\n"
                + "O|STANDARD|engineering|" + b64Eng + "|TORCH:8\n"
                + "O|STANDARD|equipment|" + b64Eq + "|IRON_PICKAXE:1\n"
                + "O|STANDARD|memorial|" + b64Mem + "|WHITE_BANNER:1\n";
        Path dupFile = dir.resolve("dup-player-p2a.ledger");
        Files.write(dupFile, DurableCanonicalStore.frameCanonicalBody(dupPlayerBody));
        expectLegacyFormatError(() -> LegacyFormatReader.readP2aReceiptLedger(dupFile),
                "duplicate player in same P2A chapter rejected");

        String badEmptyBody = "P2A-RECEIPT-LEDGER|1\n"
                + "chapters|1\n"
                + "C|1|" + dummyHash + "|" + dummyHash + "|" + dummyHash + "|0|1|1\n"
                + "T|IRON_INGOT|6\n"
                + "P|" + WARP1 + "|0|1|0.0000000000|NONE|0|-|-|EMPTY|engineering|TORCH:8\n";
        Path badEmptyFile = dir.resolve("bad-empty-p2a.ledger");
        Files.write(badEmptyFile, DurableCanonicalStore.frameCanonicalBody(badEmptyBody));
        expectLegacyFormatError(() -> LegacyFormatReader.readP2aReceiptLedger(badEmptyFile),
                "EMPTY P2A receipt with lockedChoice/delivery rejected");
    }

    // 3. LegacyClaimOverlay immutable locked choice/delivery across manual reconcile & cold restart
    private static void testOverlayImmutableChoiceDeliveryAcrossReconcileAndRestart(Path dir) throws Exception {
        Path serverRoot = dir.resolve("qa-server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        var built = QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dataDir, "mig-ov", "season-2");
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path p2a = dataDir.resolve("p2a-rewards.ledger");

        // Step A: Begin claim of WARP1's unchosen lp-c1 with choice "engineering", fail delivery -> IN_FLIGHT, then reconcile back to AVAILABLE
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            var facade = br.activeFacade();
            var catalog = UnifiedRewardCatalog.openReadOnly(facade, dataDir, camp, p2a);
            var coord = new SimulatedRewardDeliveryCoordinator(facade, catalog,
                    new SimulatedRewardDeliveryCoordinator.DeliveryGateway() {
                        @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
                        @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return false; } // simulate failure!
                        @Override public void savePlayerData(UUID player) {}
                    });

            var res = coord.claim(RewardSourceKind.LEGACY_P2A, "p2a_c1", WARP1, "engineering");
            check(res.code() == ClaimOutcomeCode.DELIVERY_UNCERTAIN_IN_FLIGHT, "failed delivery left IN_FLIGHT");
            check(coord.reconcileInFlight(RewardSourceKind.LEGACY_P2A, "p2a_c1", WARP1, false),
                    "manual reconcile(not-delivered) returns to AVAILABLE");
        }

        // Step B: Cold restart -> locked choice "engineering" & delivery MUST persist and be IMMUTABLE!
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            var facade = br.activeFacade();
            var ov = facade.legacyClaimOverlay().orElseThrow();
            var catalog = UnifiedRewardCatalog.openReadOnly(facade, dataDir, camp, p2a);

            check("engineering".equals(ov.lockedChoice(RewardSourceKind.LEGACY_P2A, "p2a_c1", WARP1).orElse("")),
                    "overlay lockedChoice survived cold restart");
            var entry = catalog.findEntry(RewardSourceKind.LEGACY_P2A, "p2a_c1", WARP1).orElseThrow();
            check(entry.effectiveStatus() == ReceiptStatus.AVAILABLE
                    && entry.resolution() == EntryResolution.RESOLVED_EXACT
                    && "engineering".equals(entry.lockedChoice())
                    && entry.selectableChoices().isEmpty(),
                    "catalog surfaces overlay-locked choice as RESOLVED_EXACT (no longer switchable)");

            // Direct overlay attempt to overwrite with different choice/delivery MUST be refused!
            check(!ov.beginClaim(RewardSourceKind.LEGACY_P2A, "p2a_c1", WARP1, ReceiptStatus.AVAILABLE,
                    "equipment", Map.of("IRON_INGOT", 6, "IRON_PICKAXE", 1)),
                    "overlay refuses overwriting locked choice/delivery");

            var coord = new SimulatedRewardDeliveryCoordinator(facade, catalog,
                    new SimulatedRewardDeliveryCoordinator.DeliveryGateway() {
                        @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
                        @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return true; }
                        @Override public void savePlayerData(UUID player) {}
                    });
            // Coordinator refuses switching to equipment
            var sw = coord.claim(RewardSourceKind.LEGACY_P2A, "p2a_c1", WARP1, "equipment");
            check(sw.code() == ClaimOutcomeCode.INVALID_CHOICE, "coordinator refuses changing locked choice");
            // Retrying with locked choice (or null) succeeds and commits DONE!
            var ok = coord.claim(RewardSourceKind.LEGACY_P2A, "p2a_c1", WARP1, "engineering");
            check(ok.code() == ClaimOutcomeCode.DELIVERED && ok.deliveredItems().get("TORCH") == 8,
                    "retrying locked choice succeeds with exact items");
            // Repeat claim strictly refused
            var dup = coord.claim(RewardSourceKind.LEGACY_P2A, "p2a_c1", WARP1, "engineering");
            check(dup.code() == ClaimOutcomeCode.NOT_PAYABLE, "repeat claim refused after DONE");
        }
        check(built.legacyCampaignSha256().equals(DurableCanonicalStore.sha256File(camp)), "legacy campaign immutable");
        check(built.legacyP2aSha256().equals(DurableCanonicalStore.sha256File(p2a)), "legacy p2a immutable");
    }

    // 4. Coordinator NEVER reports success when durable reconcile fails/throws
    private static void testCoordinatorFailedReconcileNeverReportsSuccess(Path dir) throws Exception {
        Path serverRoot = dir.resolve("qa-server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dataDir, "mig-rf", "season-2");
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path p2a = dataDir.resolve("p2a-rewards.ledger");

        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            var facade = br.activeFacade();
            var ov = facade.legacyClaimOverlay().orElseThrow();
            var catalog = UnifiedRewardCatalog.openReadOnly(facade, dataDir, camp, p2a);
            int[] writes = {0};
            // Allow 1st persist (beginClaim -> IN_FLIGHT), fail 2nd persist (reconcileInFlight -> DONE)!
            ov.setFaultHook((pt, p) -> {
                if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    writes[0]++;
                    if (writes[0] == 2) throw new IOException("SIM_RECONCILE_DISK_ERR");
                }
            });
            var coord = new SimulatedRewardDeliveryCoordinator(facade, catalog,
                    new SimulatedRewardDeliveryCoordinator.DeliveryGateway() {
                        @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
                        @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return true; }
                        @Override public void savePlayerData(UUID player) {}
                    });
            var res = coord.claim(RewardSourceKind.LEGACY_CAMPAIGN, "c1", WARP1, null);
            check(res.code() == ClaimOutcomeCode.RECONCILE_FAILED_IN_FLIGHT,
                    "failed durable reconcile MUST return RECONCILE_FAILED_IN_FLIGHT, never DELIVERED");
            check(ov.fault().isPresent(), "overlay entered sticky fault");
        }

        // Cold restart -> receipt MUST still be IN_FLIGHT on disk!
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            var catalog = UnifiedRewardCatalog.openReadOnly(br.activeFacade(), dataDir, camp, p2a);
            var e = catalog.findEntry(RewardSourceKind.LEGACY_CAMPAIGN, "c1", WARP1).orElseThrow();
            check(e.effectiveStatus() == ReceiptStatus.IN_FLIGHT && !e.payable(),
                    "receipt remains IN_FLIGHT on disk after failed reconcile & restart");
        }
    }

    // 5. Batch 4 QA_P3_Warp1/2 short tokens, DONE, unresolved banner, locked choice, custom/XP fail-closed
    private static void testBatch4FixtureTokensLockedChoiceAndCustomKeyFailClosed(Path dir) throws Exception {
        Path serverRoot = dir.resolve("qa-server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dataDir, "mig-tok", "season-2");
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path p2a = dataDir.resolve("p2a-rewards.ledger");

        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            var catalog = UnifiedRewardCatalog.openReadOnly(br.activeFacade(), dataDir, camp, p2a);

            // Short tokens resolve strictly for own player
            var w1Comp = catalog.findEntryByToken("comp", WARP1).orElseThrow();
            check(w1Comp.payable() && w1Comp.exactItems().get("BREAD") == 12, "Warp1 comp token");
            var w1C1 = catalog.findEntryByToken("lc-c1", WARP1).orElseThrow();
            check(w1C1.payable() && w1C1.exactItems().get("BAKED_POTATO") == 4, "Warp1 lc-c1 token");
            var w1P1 = catalog.findEntryByToken("lc-p1", WARP1).orElseThrow();
            check(!w1P1.payable() && w1P1.resolution() == EntryResolution.UNRESOLVED_NATIVE_MAPPING,
                    "Warp1 lc-p1 custom banner unresolved & non-payable");
            var w1Lp = catalog.findEntryByToken("lp-c1", WARP1).orElseThrow();
            check(w1Lp.payable() && w1Lp.resolution() == EntryResolution.RESOLVED_WITH_CHOICE, "Warp1 lp-c1 selectable");

            // Warp2: lc-c1 is DONE (non-payable), lp-c1 is pre-locked to engineering
            var w2C1 = catalog.findEntryByToken("lc-c1", WARP2).orElseThrow();
            check(w2C1.originalStatus() == ReceiptStatus.DONE && !w2C1.payable(), "Warp2 lc-c1 original DONE non-payable");
            var w2Lp = catalog.findEntryByToken("lp-c1", WARP2).orElseThrow();
            check(w2Lp.payable() && w2Lp.resolution() == EntryResolution.RESOLVED_EXACT
                    && "engineering".equals(w2Lp.lockedChoice())
                    && w2Lp.exactItems().get("IRON_INGOT") == 4
                    && w2Lp.exactItems().get("TORCH") == 8, "Warp2 lp-c1 pre-locked engineering");

            // Custom/XP keys must NEVER be accepted as vanilla items
            for (String custom : List.of("XP", "EXPERIENCE", "TPA_COUPON", "CUSTOM_TOKEN", "SF_ELECTRIC_FURNACE")) {
                check(!UnifiedRewardCatalog.defaultPureItemKeyCheck(custom), "custom/XP key rejected: " + custom);
            }
        }
    }

    // 6. SeasonEraTransitionAdapter against QA-only FileDifficultyFixture
    private static void testSeasonEraTransitionAdapterAndDifficultyFixture(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path ledgerFile = dir.resolve("season-era-v1.ledger");
        Path diffFile = dir.resolve("qa-difficulty.fixture");
        FileDifficultyFixture diff = new FileDifficultyFixture(diffFile, 0);

        try (var sl = SeasonLedger.createNew(ledgerFile, "season-era", chapterRule("season-era", 1))) {
            var adapter = new SeasonEraTransitionAdapter(sl, diff);
            check(adapter.handleStartupRecoveryCheck().code() == TransitionOutcomeCode.HEALTHY_NO_TRANSITION,
                    "initial startup check healthy");
            check(adapter.requestAdvance(WARP1).code() == TransitionOutcomeCode.REJECTED_NOT_READY,
                    "advance rejected before 4 chapters done");

            // Complete Era 0 (C1..C4)
            completeChapter(sl, 1, "ea");
            for (int ch = 2; ch <= 4; ch++) {
                sl.openChapter(chapterRule("season-era", ch));
                completeChapter(sl, ch, "ea");
            }

            // Simulate difficulty apply failure -> NEEDS_RECONCILIATION (no forced advance!)
            check(adapter.requestAdvance(WARP1).code() == TransitionOutcomeCode.REQUESTED, "Era 0 requested");
            diff.setFailNextApply(true);
            var failRes = adapter.executeApplyAndConfirm(0);
            check(failRes.code() == TransitionOutcomeCode.NEEDS_RECONCILIATION
                    && sl.currentEra() == 0
                    && sl.eraTransitionState() == EraTransitionState.RECONCILIATION_REQUIRED,
                    "apply failure marks RECONCILIATION_REQUIRED without advancing era");

            // Reconcile abort back to REQUESTED + difficulty 0
            var abortRes = adapter.reconcile(0, false);
            check(abortRes.code() == TransitionOutcomeCode.ABORTED_TO_REQUESTED
                    && sl.currentEra() == 0 && diff.readEffectiveDifficulty() == 0,
                    "reconcile abort restored REQUESTED + difficulty 0");

            // Execute clean Era 0 -> Era 1
            var ok0 = adapter.executeApplyAndConfirm(0);
            check(ok0.code() == TransitionOutcomeCode.APPLIED_AND_CONFIRMED
                    && sl.currentEra() == 1 && diff.readEffectiveDifficulty() == 1,
                    "Era 0 -> 1 confirmed with difficulty 1");

            // Complete Era 1 (C5..C8) and leave in APPLYING to test cold-restart recovery!
            for (int ch = 5; ch <= 8; ch++) {
                sl.openChapter(chapterRule("season-era", ch));
                completeChapter(sl, ch, "ea");
            }
            check(sl.requestEraAdvance(WARP2) && sl.beginApplyEraAdvance(), "Era 1 left in APPLYING");
        }

        // Cold restart while APPLYING -> handleStartupRecoveryCheck MUST mark RECONCILIATION_REQUIRED (NO auto-advance!)
        try (var sl = SeasonLedger.openExisting(ledgerFile, "season-era")) {
            var adapter = new SeasonEraTransitionAdapter(sl, diff);
            var rec = adapter.handleStartupRecoveryCheck();
            check(rec.code() == TransitionOutcomeCode.NEEDS_RECONCILIATION
                    && sl.currentEra() == 1
                    && sl.eraTransitionState() == EraTransitionState.RECONCILIATION_REQUIRED,
                    "APPLYING on cold restart treated as NEEDS_RECONCILIATION (no auto-advance)");
            // Audited reconcile confirms Era 1 -> Era 2 + difficulty 2
            var c1 = adapter.reconcile(1, true);
            check(c1.code() == TransitionOutcomeCode.APPLIED_AND_CONFIRMED
                    && sl.currentEra() == 2 && diff.readEffectiveDifficulty() == 2,
                    "reconciled Era 1 -> 2 + difficulty 2");

            // Complete Era 2 (C9..C12) -> Era 3 (diff 3), then Era 3 (C13..C16) -> Era 4 (diff STILL 3, no 5th difficulty!)
            for (int era = 2; era <= 3; era++) {
                for (int off = 1; off <= 4; off++) {
                    int ch = era * 4 + off;
                    sl.openChapter(chapterRule("season-era", ch));
                    completeChapter(sl, ch, "ea");
                }
                check(adapter.requestAdvance(WARP1).code() == TransitionOutcomeCode.REQUESTED, "Era " + era + " requested");
                var adv = adapter.executeApplyAndConfirm(era);
                check(adv.code() == TransitionOutcomeCode.APPLIED_AND_CONFIRMED
                        && sl.currentEra() == era + 1
                        && diff.readEffectiveDifficulty() == 3,
                        "Era " + era + " -> " + (era + 1) + " confirmed with difficulty capped at 3");
            }
            check(adapter.requestAdvance(WARP1).code() == TransitionOutcomeCode.REJECTED_ERA_COMPLETED,
                    "Era 4 rejects 5th era advance");
        }
    }

    // 7. NativeSeasonRewardService material validator boundaries (offline enum + custom/XP rejection)
    private static void testNativeMaterialValidatorBoundaries() {
        for (String ok : List.of("IRON_INGOT", "BREAD", "GOLDEN_CARROT", "WHITE_BANNER",
                "EXPERIENCE_BOTTLE", "BAKED_POTATO", "TORCH", "DIAMOND", "IRON_PICKAXE")) {
            check(NativeSeasonRewardService.isKnownNonLegacyNonAirMaterial(ok), "valid native material: " + ok);
        }
        for (String bad : List.of("XP", "EXPERIENCE", "TPA_COUPON", "AIR", "CAVE_AIR",
                "LEGACY_STONE", "CUSTOM_KEY", "NOT_A_MATERIAL", "")) {
            check(!NativeSeasonRewardService.isKnownNonLegacyNonAirMaterial(bad), "invalid/custom material rejected: " + bad);
        }
    }

    // 8. Root review: exact P2A memorial banner separation (base banner stays plain, frozen UTF-8 option name) + overflow-safe pre-allocation slot math
    private static void testExactP2aMemorialBannerSeparationAndOverflowSafeSlotMath(Path dir) throws Exception {
        // Case A: Base has WHITE_BANNER:2 (MUST stay plain!), memorial choice has WHITE_BANNER:1 with frozen UTF-8 name "火种纪念旗§c"
        var entry = new UnifiedRewardCatalog.UnifiedRewardEntry(
                RewardSourceKind.LEGACY_P2A,
                "p2a_c1",
                WARP1,
                "旧贡献回馈 第 1 章",
                ReceiptStatus.AVAILABLE,
                ReceiptStatus.AVAILABLE,
                EntryResolution.RESOLVED_WITH_CHOICE,
                Map.of("IRON_INGOT", 6, "WHITE_BANNER", 2),
                Map.of("memorial", Map.of("WHITE_BANNER", 1)),
                null,
                "tier=STANDARD",
                true,
                Map.of("IRON_INGOT", 6, "WHITE_BANNER", 2),
                Map.of("memorial", Map.of("WHITE_BANNER", 1)),
                Map.of("memorial", "  火种纪念旗§c\u0007  "));

        var plan = NativeSeasonRewardService.buildDeliveryPlan(entry, "memorial");
        check(plan.error() == null, "memorial plan built cleanly");
        check(plan.plain().get("WHITE_BANNER") == 2 && plan.plain().get("IRON_INGOT") == 6,
                "base WHITE_BANNER:2 stays plain (never given memorial banner metadata)");
        check(plan.memorialBanners().get("WHITE_BANNER") == 1,
                "ONLY memorial choice WHITE_BANNER:1 receives memorial banner metadata");
        check("火种纪念旗c".equals(plan.memorialDisplayName()) && plan.memorialChapter() == 1,
                "frozen option name sanitized via safeText(...,32) and chapter=1 preserved");
        check(plan.total().get("WHITE_BANNER") == 3 && plan.total().get("IRON_INGOT") == 6,
                "merged total equals base + choice");

        // Case B: Blank option name falls back to exact P2A default "纪念旗帜"
        var blankNameEntry = new UnifiedRewardCatalog.UnifiedRewardEntry(
                RewardSourceKind.LEGACY_P2A, "p2a_c2", WARP1, "旧贡献回馈 第 2 章",
                ReceiptStatus.AVAILABLE, ReceiptStatus.AVAILABLE, EntryResolution.RESOLVED_WITH_CHOICE,
                Map.of("IRON_INGOT", 4), Map.of("memorial", Map.of("WHITE_BANNER", 1)),
                null, "", true,
                Map.of("IRON_INGOT", 4), Map.of("memorial", Map.of("WHITE_BANNER", 1)),
                Map.of("memorial", "   "));
        var blankPlan = NativeSeasonRewardService.buildDeliveryPlan(blankNameEntry, "memorial");
        check(blankPlan.error() == null && "纪念旗帜".equals(blankPlan.memorialDisplayName()) && blankPlan.memorialChapter() == 2,
                "blank frozen option name falls back to P2A default '纪念旗帜'");

        // Case C: Missing option definition fails closed (never guesses)
        var missingOptEntry = new UnifiedRewardCatalog.UnifiedRewardEntry(
                RewardSourceKind.LEGACY_P2A, "p2a_c1", WARP1, "旧贡献回馈 第 1 章",
                ReceiptStatus.AVAILABLE, ReceiptStatus.AVAILABLE, EntryResolution.RESOLVED_EXACT,
                Map.of("WHITE_BANNER", 1), Map.of(), "memorial", "", true,
                Map.of(), Map.of(), Map.of());
        var missingPlan = NativeSeasonRewardService.buildDeliveryPlan(missingOptEntry, "memorial");
        check(missingPlan.error() != null, "missing choice option fails closed without guessing");

        // Case D: Overflow-safe pre-allocation slot math (rejects 100,000 items > 36 slots with O(1) cost, zero ItemStack created)
        long slots = NativeSeasonRewardService.computeRequiredSlots(
                Map.of("IRON_INGOT", 100_000, "WHITE_BANNER", 2),
                Map.of("WHITE_BANNER", 1),
                id -> id.endsWith("_BANNER") ? 16 : 64);
        check(slots == 1563L + 1L + 1L, "exact overflow-safe slot calculation: 1563 + 1 + 1 = 1565, got " + slots);
        check(slots > 36, "oversized delivery > 36 storage slots rejected before any ItemStack allocation");
    }

    private static FrozenChapterRules chapterRule(String seasonId, int ch) {
        int era = (ch - 1) / 4;
        List<Integer> prereqs = ch == 1 ? List.of() : List.of(ch - 1);
        return FrozenChapterRules.freeze(
                seasonId, 1, ch, era, prereqs,
                List.of(new GoalSpec("c" + ch + "_g1", 1, true, "visit", 1, 100)),
                Map.of("IRON_INGOT", 8));
    }

    private static void completeChapter(SeasonLedger sl, int ch, String tag) {
        check(sl.creditObservation(ch, "c" + ch + "_g1", WARP1, tag + "-c" + ch, 1) == 1, "C" + ch + " done");
        check(sl.isChapterCompleted(ch), "C" + ch + " COMPLETED");
    }

    @FunctionalInterface interface ThrowingRunnable { void run() throws Exception; }

    private static void expectLegacyFormatError(ThrowingRunnable r, String msg) {
        boolean caught = false;
        try { r.run(); } catch (LegacyFormatException ex) { caught = true; } catch (Exception ignored) {}
        check(caught, "expected LegacyFormatException: " + msg);
    }
}
