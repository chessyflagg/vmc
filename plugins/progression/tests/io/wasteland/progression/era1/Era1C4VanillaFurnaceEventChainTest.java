package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.ArmRequest;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.Code;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.Decision;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.ExtractObservation;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.Recipe;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.RegisteredOrder;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.SmeltObservation;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.Tracker;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.VerifiedOrder;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 纯 Java 回归测试：不启动 Paper/Bukkit，不读写文件，不联网。
 * 覆盖 ROOT-AUDIT 对 45 原版公共炉真实事件链的修复要求：
 * 一煤已消耗仍可 arm、未烧且无燃料拒绝、快速取出、部分取出合计、漏斗/生命周期失效、错误成员/产物、
 * 重复 token、下一 tick 重读污染审查、合法成员连续添料边界、单次 VerifiedOrder 与版本/配方约束。
 */
public final class Era1C4VanillaFurnaceEventChainTest {
    private static final String WORLD = "wasteland";
    private static final int X = 1060;
    private static final int Y = 70;
    private static final int Z = 1060;
    private static final UUID REP = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final UUID MEMBER = UUID.fromString("00000000-0000-0000-0000-000000000102");
    private static final UUID MEMBER2 = UUID.fromString("00000000-0000-0000-0000-000000000103");
    private static final UUID OUTSIDER = UUID.fromString("00000000-0000-0000-0000-000000000999");

    private static int checks;

    public static void main(String[] args) {
        oneCoalAlreadyConsumedStillArms();
        unburntWithoutFuelIsRefusedAndActiveBurnNeverBypassesRecipe();
        legacyArmConstructorStillWorks();
        quickExtractionSameTickIsNotRefused();
        interleavedQuickSingleExtractionsReachVerified();
        partialExtractionsAreSummed();
        hopperInvalidationAndChunkUnloadInvalidate();
        quitInvalidatesParticipantsButNotOutsiders();
        expiryAndClockBackwardsNeverCredit();
        wrongMemberWrongOutputAndOverCapInvalidate();
        duplicateTokensDoNotDoubleCount();
        recheckAllowsLegalContinuousAddWithoutReset();
        recheckInvalidatesInputAndOutputPollution();
        allSevenRecipesAndVersionGate();
        singleUseVerifiedOrderAndLedgerReceipt();
        System.out.println("Era1C4VanillaFurnaceEventChainTest PASS checks=" + checks);
    }

    private static void oneCoalAlreadyConsumedStillArms() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker tracker = new Tracker();
        ArmRequest coalConsumed = arm(order, REP, "IRON_ORE", 8, "", 0, "", 0, 1_000L, 1_599, true);
        check(coalConsumed.activeBurn(), "activeBurnTicks > 0 must be active burn evidence");
        Decision decision = tracker.recheckOrArm(coalConsumed);
        eq(Code.ARMED, decision.code(), "single coal already consumed + real burnTime>0 must arm");
        check(decision.accepted(), "consumed single coal arm must be accepted");
        eq(1, tracker.activeSessions(), "armed session must be active");

        Tracker fuelStillThere = new Tracker();
        Decision legalFuel = fuelStillThere.recheckOrArm(arm(order, MEMBER, "IRON_ORE", 8, "", 0, "COAL", 1, 1_100L, 0, true));
        eq(Code.ARMED, legalFuel.code(), "legal coal in fuel slot must arm even before active burn");
        check(legalFuel.accepted(), "legal fuel arm accepted");

        Tracker charcoal = new Tracker();
        eq(Code.ARMED, charcoal.recheckOrArm(arm(order, MEMBER2, "IRON_ORE", 8, "", 0, "CHARCOAL", 1, 1_200L, 0, true)).code(),
                "legal charcoal must arm");
    }

    private static void unburntWithoutFuelIsRefusedAndActiveBurnNeverBypassesRecipe() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker tracker = new Tracker();
        Decision noFuel = tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "", 0, 2_000L, 0, true));
        eq(Code.FUEL_NOT_PROVEN, noFuel.code(), "unburnt and no fuel must be refused");
        check(!noFuel.accepted() && noFuel.verified().isEmpty(), "no fuel refusal cannot verify");
        eq(0, tracker.activeSessions(), "no fuel leaves no active session");

        eq(Code.FUEL_NOT_PROVEN, tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 0, 2_001L, 0, true)).code(),
                "zero amount coal without active burn is not fuel");
        eq(Code.FUEL_NOT_PROVEN, tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "", 0, 2_002L, -5, true)).code(),
                "negative burnTime is not active burn evidence");

        eq(Code.INPUT_NOT_ENOUGH,
                tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 7, "", 0, "", 0, 2_003L, 1_500, true)).code(),
                "active burn must not bypass input >= 8");
        eq(Code.INPUT_NOT_ENOUGH,
                tracker.recheckOrArm(arm(order, REP, "DIRT", 8, "", 0, "", 0, 2_004L, 1_500, true)).code(),
                "active burn must not bypass fixed registered input");
        eq(Code.OUTPUT_NOT_EMPTY,
                tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "IRON_INGOT", 1, "", 0, 2_006L, 1_500, true)).code(),
                "active burn must not bypass empty result slot");
        eq(Code.NOT_SURVIVAL_MEMBER,
                tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "", 0, 2_007L, 1_500, false)).code(),
                "only survival member can arm");
        eq(Code.UNAUTHORIZED_ACTOR,
                tracker.recheckOrArm(arm(order, OUTSIDER, "IRON_ORE", 8, "", 0, "", 0, 2_008L, 1_500, true)).code(),
                "outsider can never arm");
        eq(0, tracker.activeSessions(), "all refused arms leave no session");
    }

    private static void legacyArmConstructorStillWorks() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        ArmRequest legacy = new ArmRequest(order, REP, WORLD, X, Y, Z, "FURNACE", true,
                "IRON_ORE", 8, "", 0, "COAL", 1, 3_000L);
        check(!legacy.activeBurn(), "legacy constructor defaults activeBurnTicks=0");
        eq(Code.ARMED, new Tracker().arm(legacy).code(), "legacy 15-arg ArmRequest constructor must still arm with legal fuel");
        Decision oldRefusal = new Tracker().arm(new ArmRequest(order, REP, WORLD, X, Y, Z, "FURNACE", true,
                "IRON_ORE", 8, "", 0, "", 0, 3_001L));
        eq(Code.FUEL_NOT_PROVEN, oldRefusal.code(), "legacy constructor without fuel still refused");

        Tracker active = new Tracker();
        eq(Code.ARMED, active.arm(legacy).code(), "first arm");
        Decision second = active.arm(new ArmRequest(order, REP, WORLD, X, Y, Z, "FURNACE", true,
                "IRON_ORE", 8, "", 0, "COAL", 1, 3_002L));
        eq(Code.INVALID_ORDER, second.code(), "legacy arm must still refuse duplicate active order");
        eq(1, active.activeSessions(), "duplicate arm does not replace active session");
    }

    private static void quickExtractionSameTickIsNotRefused() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker tracker = new Tracker();
        eq(Code.ARMED, tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "", 0, 4_000L, 1_599, true)).code(), "arm");
        for (int i = 1; i <= 8; i++) {
            Decision d = tracker.observeSmelt(smelt(order, "quick-s-" + i, "IRON_ORE", "IRON_INGOT", 8, 1, 4_000L + i));
            eq(Code.PROGRESS, d.code(), "smelt " + i + " accepted");
            check(d.accepted(), "smelt accepted");
            eq(i, d.observedBatches(), "batch counter " + i);
            eq(i, d.observedOutput(), "produced output counter " + i);
        }
        // Same tick timestamp as the 8th smelt, no delay/tick wait allowed.
        Decision extract = tracker.observeExtract(extract("quick-x-final", MEMBER, "IRON_INGOT", 8, 4_008L));
        eq(Code.VERIFIED, extract.code(), "extract immediately after 8th smelt must verify without arbitrary delay");
        check(extract.verified().isPresent(), "quick extraction yields VerifiedOrder");
        VerifiedOrder v = extract.verified().get();
        eq(8, v.batches(), "8 batches");
        eq(8, v.outputAmount(), "8 actual outputs");
        eq(MEMBER, v.extractor(), "real extracting member retained");
        eq(REP, v.representative(), "ledger attribution remains registered representative");
        eq(0, tracker.activeSessions(), "verified session consumed once");
    }

    private static void interleavedQuickSingleExtractionsReachVerified() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker tracker = new Tracker();
        eq(Code.ARMED, tracker.recheckOrArm(arm(order, MEMBER, "IRON_ORE", 8, "", 0, "COAL", 1, 5_000L, 0, true)).code(), "arm");
        for (int i = 1; i <= 8; i++) {
            Decision s = tracker.observeSmelt(smelt(order, "inter-s-" + i, "IRON_ORE", "IRON_INGOT", 1, 1, 5_000L + i));
            eq(Code.PROGRESS, s.code(), "interleaved smelt accepted");
            UUID extractor = (i % 2 == 0) ? MEMBER2 : MEMBER;
            Decision e = tracker.observeExtract(extract("inter-x-" + i, extractor, "IRON_INGOT", 1, 5_000L + i));
            eq(i == 8 ? Code.VERIFIED : Code.PROGRESS, e.code(), "same-tick single item extraction " + i);
            if (i < 8) check(e.accepted() && e.verified().isEmpty(), "partial extraction remains progress");
            else check(e.verified().isPresent(), "8th real single extraction completes");
        }
    }

    private static void partialExtractionsAreSummed() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker tracker = new Tracker();
        eq(Code.ARMED, tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 6_000L, 0, true)).code(), "arm");
        for (int i = 1; i <= 8; i++) {
            eq(Code.PROGRESS, tracker.observeSmelt(smelt(order, "part-s-" + i, "IRON_ORE", "IRON_INGOT", 1, 1, 6_000L + i)).code(), "smelt");
        }
        Decision p1 = tracker.observeExtract(extract("part-x-1", MEMBER, "IRON_INGOT", 3, 6_010L));
        eq(Code.PROGRESS, p1.code(), "extract 3/8 not yet verified");
        check(p1.accepted() && p1.verified().isEmpty(), "3/8 progress");
        Decision p2 = tracker.observeExtract(extract("part-x-2", MEMBER2, "IRON_INGOT", 2, 6_011L));
        eq(Code.PROGRESS, p2.code(), "extract 2 more = 5/8 not verified");
        check(p2.accepted() && p2.verified().isEmpty(), "5/8 progress");
        Decision p3 = tracker.observeExtract(extract("part-x-3", MEMBER, "IRON_INGOT", 1, 6_012L));
        eq(Code.PROGRESS, p3.code(), "extract 1 more = 6/8 not verified");
        Decision p4 = tracker.observeExtract(extract("part-x-4", MEMBER, "IRON_INGOT", 2, 6_013L));
        eq(Code.VERIFIED, p4.code(), "extract final 2 = 8/8 totals verified");
        check(p4.verified().isPresent(), "partial sums verified");
        eq(8, p4.verified().get().outputAmount(), "8 total actual output");

        Tracker interleaved = new Tracker();
        eq(Code.ARMED, interleaved.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 6_100L, 0, true)).code(), "arm");
        for (int i = 1; i <= 2; i++) {
            eq(Code.PROGRESS, interleaved.observeSmelt(smelt(order, "pi-s-" + i, "IRON_ORE", "IRON_INGOT", 1, 1, 6_100L + i)).code(), "smelt");
        }
        Decision early = interleaved.observeExtract(extract("pi-x-1", MEMBER, "IRON_INGOT", 1, 6_103L));
        eq(Code.PROGRESS, early.code(), "partial extraction before all batches is allowed within witnessed output");
        check(early.accepted() && early.verified().isEmpty(), "early partial progress");
        for (int i = 3; i <= 8; i++) {
            eq(Code.PROGRESS, interleaved.observeSmelt(smelt(order, "pi-s-" + i, "IRON_ORE", "IRON_INGOT", 1, 1, 6_100L + i)).code(), "smelt rest");
        }
        Decision finish = interleaved.observeExtract(extract("pi-x-2", MEMBER2, "IRON_INGOT", 7, 6_109L));
        eq(Code.VERIFIED, finish.code(), "1 early + 7 later = 8 actual extracts verified");
        check(finish.verified().isPresent(), "interleaved partial sum verified");
    }

    private static void hopperInvalidationAndChunkUnloadInvalidate() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker hopper = new Tracker();
        eq(Code.ARMED, hopper.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 7_000L, 0, true)).code(), "arm");
        for (int i = 1; i <= 4; i++) {
            eq(Code.PROGRESS, hopper.observeSmelt(smelt(order, "hop-s-" + i, "IRON_ORE", "IRON_INGOT", 1, 1, 7_000L + i)).code(), "smelt before hopper");
        }
        // Mirrors InventoryMoveItemEvent whose source OR destination touches the registered furnace.
        hopper.invalidateFurnace(WORLD, X, Y, Z);
        eq(0, hopper.activeSessions(), "hopper touching registered furnace invalidates evidence");
        eq(Code.INVALIDATION, hopper.observeSmelt(smelt(order, "hop-s-after", "IRON_ORE", "IRON_INGOT", 1, 1, 7_010L)).code(),
                "post-hopper smelt cannot resurrect invalid chain");
        eq(Code.INVALIDATION, hopper.observeExtract(extract("hop-x-after", MEMBER, "IRON_INGOT", 1, 7_011L)).code(),
                "hopper-only extraction without real player extract never credits");

        Tracker unload = new Tracker();
        eq(Code.ARMED, unload.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 7_100L, 0, true)).code(), "arm");
        eq(Code.PROGRESS, unload.observeSmelt(smelt(order, "unload-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 7_101L)).code(), "smelt");
        unload.invalidateChunk(WORLD, X >> 4, Z >> 4);
        eq(0, unload.activeSessions(), "chunk unload invalidates session");
        eq(Code.INVALIDATION, unload.observeExtract(extract("unload-x", MEMBER, "IRON_INGOT", 1, 7_102L)).code(),
                "unloaded session extract refused");

        Tracker wrongChunk = new Tracker();
        eq(Code.ARMED, wrongChunk.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 7_200L, 0, true)).code(), "arm");
        wrongChunk.invalidateChunk(WORLD, (X >> 4) + 1, Z >> 4);
        eq(1, wrongChunk.activeSessions(), "unrelated chunk unload must not invalidate registered furnace session");
    }

    private static void quitInvalidatesParticipantsButNotOutsiders() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker extractorQuit = new Tracker();
        eq(Code.ARMED, extractorQuit.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 8_000L, 0, true)).code(), "arm");
        for (int i = 1; i <= 8; i++) {
            eq(Code.PROGRESS, extractorQuit.observeSmelt(smelt(order, "quit-s-" + i, "IRON_ORE", "IRON_INGOT", 1, 1, 8_000L + i)).code(), "smelt");
        }
        eq(Code.PROGRESS, extractorQuit.observeExtract(extract("quit-x-1", MEMBER, "IRON_INGOT", 3, 8_009L)).code(), "partial extract");
        extractorQuit.invalidatePlayer(MEMBER);
        eq(0, extractorQuit.activeSessions(), "real extractor quit invalidates temporary evidence");
        eq(Code.INVALIDATION, extractorQuit.observeExtract(extract("quit-x-2", MEMBER2, "IRON_INGOT", 5, 8_010L)).code(),
                "remaining member cannot complete invalidated chain");

        Tracker repQuit = new Tracker();
        eq(Code.ARMED, repQuit.recheckOrArm(arm(order, MEMBER, "IRON_ORE", 8, "", 0, "COAL", 1, 8_100L, 0, true)).code(), "arm");
        repQuit.invalidatePlayer(REP);
        eq(0, repQuit.activeSessions(), "representative quit invalidates temporary evidence");

        Tracker outsiderQuit = new Tracker();
        eq(Code.ARMED, outsiderQuit.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 8_200L, 0, true)).code(), "arm");
        outsiderQuit.invalidatePlayer(OUTSIDER);
        eq(1, outsiderQuit.activeSessions(), "unrelated outsider quit does not touch active evidence");
    }

    private static void expiryAndClockBackwardsNeverCredit() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker expired = new Tracker();
        long t = 9_000L;
        eq(Code.ARMED, expired.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "", 0, t, 1_500, true)).code(), "arm");
        for (int i = 1; i <= 2; i++) {
            eq(Code.PROGRESS, expired.observeSmelt(smelt(order, "exp-s-" + i, "IRON_ORE", "IRON_INGOT", 1, 1, t + i)).code(), "smelt");
        }
        eq(0, expired.expire(t + Era1C4VanillaFurnacePolicy.EVIDENCE_TTL_MS + 1L), "not expired until TTL after latest valid evidence");
        eq(1, expired.expire(t + Era1C4VanillaFurnacePolicy.EVIDENCE_TTL_MS + 3L), "expired session removed after latest valid evidence");
        eq(0, expired.activeSessions(), "expired evidence gone");
        eq(Code.INVALIDATION, expired.observeSmelt(smelt(order, "exp-s-late", "IRON_ORE", "IRON_INGOT", 1, 1, t + 100L)).code(),
                "expired evidence cannot be revived by later events");
        eq(Code.INVALIDATION, expired.observeExtract(extract("exp-x-late", MEMBER, "IRON_INGOT", 1, t + 101L)).code(),
                "expired evidence cannot credit");

        Tracker backwards = new Tracker();
        eq(Code.ARMED, backwards.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 10_000L, 0, true)).code(), "arm");
        Decision back = backwards.observeSmelt(smelt(order, "back-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 9_999L));
        eq(Code.EXPIRED, back.code(), "clock backwards invalidates evidence");
        check(!back.accepted(), "clock backwards not accepted");
        eq(0, backwards.activeSessions(), "clock backwards removes session");
    }

    private static void wrongMemberWrongOutputAndOverCapInvalidate() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker wrongMember = new Tracker();
        armAndSmeltAll(wrongMember, order, "wm", 11_000L);
        Decision outsider = wrongMember.observeExtract(extract("wm-x-out", OUTSIDER, "IRON_INGOT", 1, 11_100L));
        eq(Code.WRONG_EXTRACTOR, outsider.code(), "non-member extraction invalidates");
        check(!outsider.accepted(), "outsider rejected");
        eq(0, wrongMember.activeSessions(), "wrong member destroys chain");
        eq(Code.INVALIDATION, wrongMember.observeExtract(extract("wm-x-good", MEMBER, "IRON_INGOT", 8, 11_101L)).code(),
                "wrong-member invalidated chain cannot later verify");

        Tracker wrongOutput = new Tracker();
        armAndSmeltAll(wrongOutput, order, "wo", 12_000L);
        Decision badItem = wrongOutput.observeExtract(extract("wo-x-bad", MEMBER, "GOLD_INGOT", 1, 12_100L));
        eq(Code.WRONG_OUTPUT, badItem.code(), "wrong extracted material invalidates");
        eq(0, wrongOutput.activeSessions(), "wrong output destroys chain");

        Tracker overCap = new Tracker();
        armAndSmeltAll(overCap, order, "oc", 13_000L);
        Decision tooMany = overCap.observeExtract(extract("oc-x-big", MEMBER, "IRON_INGOT", 9, 13_100L));
        eq(Code.OUTPUT_OVER_CAP, tooMany.code(), "single extract > 8 over cap invalidates");
        eq(0, overCap.activeSessions(), "over cap destroys chain");

        Tracker early = new Tracker();
        eq(Code.ARMED, early.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 14_000L, 0, true)).code(), "arm");
        eq(Code.PROGRESS, early.observeSmelt(smelt(order, "early-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 14_001L)).code(), "one batch");
        Decision tooEarly = early.observeExtract(extract("early-x", MEMBER, "IRON_INGOT", 2, 14_002L));
        eq(Code.OUTPUT_OVER_CAP, tooEarly.code(), "extract beyond actually witnessed production invalidates");
        eq(0, early.activeSessions(), "over-witnessed extraction destroys chain");

        Tracker tooManyBatches = new Tracker();
        armAndSmeltAll(tooManyBatches, order, "tm", 15_000L);
        Decision ninth = tooManyBatches.observeSmelt(smelt(order, "tm-s-9", "IRON_ORE", "IRON_INGOT", 1, 1, 15_100L));
        eq(Code.TOO_MANY_BATCHES, ninth.code(), "ninth batch invalidates");
        check(!ninth.accepted(), "ninth rejected");
        eq(0, tooManyBatches.activeSessions(), "too many batches destroys chain");

        Tracker wrongSmelt = new Tracker();
        eq(Code.ARMED, wrongSmelt.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 16_000L, 0, true)).code(), "arm");
        Decision badSmelt = wrongSmelt.observeSmelt(smelt(order, "wrong-s", "IRON_ORE", "GOLD_INGOT", 1, 1, 16_001L));
        eq(Code.INVALID_SMELT_EVENT, badSmelt.code(), "wrong smelt result invalidates");
        eq(0, wrongSmelt.activeSessions(), "wrong smelt destroys chain");
    }

    private static void duplicateTokensDoNotDoubleCount() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker tracker = new Tracker();
        eq(Code.ARMED, tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 17_000L, 0, true)).code(), "arm");
        Decision first = tracker.observeSmelt(smelt(order, "dup-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 17_001L));
        eq(Code.PROGRESS, first.code(), "first token accepted");
        Decision duplicateSmelt = tracker.observeSmelt(smelt(order, "dup-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 17_002L));
        eq(Code.DUPLICATE_EVENT, duplicateSmelt.code(), "duplicate smelt token rejected");
        check(!duplicateSmelt.accepted(), "duplicate smelt not accepted");
        eq(1, duplicateSmelt.observedBatches(), "duplicate smelt did not increment batches");
        eq(1, tracker.activeSessions(), "duplicate smelt did not destroy valid chain");
        for (int i = 2; i <= 8; i++) {
            Decision s = tracker.observeSmelt(smelt(order, "dup-s-" + i, "IRON_ORE", "IRON_INGOT", 1, 1, 17_000L + i));
            eq(Code.PROGRESS, s.code(), "remaining unique smelt accepted");
            eq(i, s.observedBatches(), "unique smelt increments exactly once");
        }
        Decision p3 = tracker.observeExtract(extract("dup-x-1", MEMBER, "IRON_INGOT", 3, 17_010L));
        eq(Code.PROGRESS, p3.code(), "extract 3 accepted");
        Decision duplicateExtract = tracker.observeExtract(extract("dup-x-1", MEMBER, "IRON_INGOT", 3, 17_011L));
        eq(Code.DUPLICATE_EVENT, duplicateExtract.code(), "duplicate extract token rejected");
        check(!duplicateExtract.accepted(), "duplicate extract not accepted");
        eq(1, tracker.activeSessions(), "duplicate extract token did not destroy chain");
        Decision p5 = tracker.observeExtract(extract("dup-x-2", MEMBER, "IRON_INGOT", 5, 17_012L));
        eq(Code.VERIFIED, p5.code(), "only 3+5=8 real extract accepted; duplicate 3 was not counted");
        check(p5.verified().isPresent(), "verified after unique tokens only");
        eq("dup-x-2", p5.verified().get().eventId(), "final verified token is the final real extract token");
    }

    private static void recheckAllowsLegalContinuousAddWithoutReset() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker tracker = new Tracker();
        eq(Code.ARMED, tracker.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "", 0, 18_000L, 1_500, true)).code(), "arm with burned coal");
        eq(Code.PROGRESS, tracker.observeSmelt(smelt(order, "add-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 18_001L)).code(), "smelt 1");
        eq(Code.PROGRESS, tracker.observeSmelt(smelt(order, "add-s-2", "IRON_ORE", "IRON_INGOT", 1, 1, 18_002L)).code(), "smelt 2");
        // Authorized survival member legally adds more of the SAME registered input while 2 outputs remain in result slot.
        ArmRequest legalAdd = arm(order, MEMBER, "IRON_ORE", 14, "IRON_INGOT", 2, "", 0, 18_003L, 1_200, true);
        Decision recheck = tracker.recheckOrArm(legalAdd);
        eq(Code.PROGRESS, recheck.code(), "legal same-input addition is accepted recheck, not re-arm");
        check(recheck.accepted() && recheck.verified().isEmpty(), "legal add keeps active chain");
        eq(2, recheck.observedBatches(), "legal add does not reset or create batches");
        eq(2, recheck.observedOutput(), "legal add does not create production");
        eq(1, tracker.activeSessions(), "still exactly one active session");
        for (int i = 3; i <= 8; i++) {
            Decision s = tracker.observeSmelt(smelt(order, "add-s-" + i, "IRON_ORE", "IRON_INGOT", 1, 1, 18_000L + i));
            eq(Code.PROGRESS, s.code(), "post-add real smelt " + i);
            eq(i, s.observedBatches(), "batch count continuous after legal add");
        }
        Decision done = tracker.observeExtract(extract("add-x", MEMBER, "IRON_INGOT", 8, 18_020L));
        eq(Code.VERIFIED, done.code(), "legal continuous addition chain completes with 8 real batches + 8 actual extracts");
        check(done.verified().isPresent(), "verified after legal continuous add");
    }

    private static void recheckInvalidatesInputAndOutputPollution() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");

        Tracker wrongInput = new Tracker();
        eq(Code.ARMED, wrongInput.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 19_000L, 0, true)).code(), "arm");
        eq(Code.PROGRESS, wrongInput.observeSmelt(smelt(order, "poll-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 19_001L)).code(), "smelt");
        Decision pollutedInput = wrongInput.recheckOrArm(arm(order, MEMBER, "DIRT", 1, "IRON_INGOT", 1, "", 0, 19_002L, 1_400, true));
        eq(Code.FURNACE_POLLUTED, pollutedInput.code(), "wrong input material pollutes and invalidates");
        eq(0, wrongInput.activeSessions(), "input pollution removes session");
        eq(Code.INVALIDATION, wrongInput.observeExtract(extract("poll-x-after", MEMBER, "IRON_INGOT", 1, 19_003L)).code(),
                "polluted chain cannot verify");

        Tracker wrongOutput = new Tracker();
        eq(Code.ARMED, wrongOutput.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 20_000L, 0, true)).code(), "arm");
        eq(Code.PROGRESS, wrongOutput.observeSmelt(smelt(order, "poll2-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 20_001L)).code(), "smelt");
        Decision pollutedOutput = wrongOutput.recheckOrArm(arm(order, MEMBER, "IRON_ORE", 7, "GOLD_INGOT", 1, "", 0, 20_002L, 1_400, true));
        eq(Code.FURNACE_POLLUTED, pollutedOutput.code(), "wrong output material pollutes and invalidates");
        eq(0, wrongOutput.activeSessions(), "wrong output pollution removes session");

        Tracker extraOutput = new Tracker();
        eq(Code.ARMED, extraOutput.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 21_000L, 0, true)).code(), "arm");
        eq(Code.PROGRESS, extraOutput.observeSmelt(smelt(order, "poll3-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 21_001L)).code(), "only 1 witnessed output");
        Decision overOutput = extraOutput.recheckOrArm(arm(order, MEMBER, "IRON_ORE", 7, "IRON_INGOT", 2, "", 0, 21_002L, 1_400, true));
        eq(Code.FURNACE_POLLUTED, overOutput.code(), "output slot exceeding witnessed remaining output invalidates");
        eq(0, extraOutput.activeSessions(), "extra output pollution removes session");

        Tracker matchingOutput = new Tracker();
        eq(Code.ARMED, matchingOutput.recheckOrArm(arm(order, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 22_000L, 0, true)).code(), "arm");
        eq(Code.PROGRESS, matchingOutput.observeSmelt(smelt(order, "poll4-s-1", "IRON_ORE", "IRON_INGOT", 1, 1, 22_001L)).code(), "smelt");
        Decision ok = matchingOutput.recheckOrArm(arm(order, MEMBER, "IRON_ORE", 7, "IRON_INGOT", 1, "", 0, 22_002L, 1_400, true));
        eq(Code.PROGRESS, ok.code(), "expected remaining witnessed output in result slot is not pollution");
        check(ok.accepted(), "normal output slot accepted by recheck");
        eq(1, matchingOutput.activeSessions(), "normal recheck keeps session");
    }

    private static void allSevenRecipesAndVersionGate() {
        String[][] recipes = {
                {"RAW_IRON", "IRON_INGOT"},
                {"RAW_COPPER", "COPPER_INGOT"},
                {"IRON_ORE", "IRON_INGOT"},
                {"DEEPSLATE_IRON_ORE", "IRON_INGOT"},
                {"COPPER_ORE", "COPPER_INGOT"},
                {"DEEPSLATE_COPPER_ORE", "COPPER_INGOT"},
                {"COBBLESTONE", "STONE"}
        };
        long t = 23_000L;
        for (String[] pair : recipes) {
            RegisteredOrder order = order(pair[0], pair[1]);
            Tracker tracker = new Tracker();
            eq(Code.ARMED, tracker.recheckOrArm(arm(order, REP, pair[0], 8, "", 0, "COAL", 1, t, 0, true)).code(), "arm " + pair[0]);
            for (int i = 1; i <= 8; i++) {
                Decision s = tracker.observeSmelt(smelt(order, pair[0] + "-s-" + i, pair[0], pair[1], 1, 1, t + i));
                eq(Code.PROGRESS, s.code(), "smelt " + pair[0]);
            }
            Decision done = tracker.observeExtract(extract(pair[0] + "-x", MEMBER, pair[1], 8, t + 9));
            eq(Code.VERIFIED, done.code(), "verified " + pair[0] + "->" + pair[1]);
            check(done.verified().isPresent(), "verified present " + pair[0]);
            eq(pair[0], done.verified().get().inputMaterial(), "verified input " + pair[0]);
            eq(pair[1], done.verified().get().outputMaterial(), "verified output " + pair[0]);
            t += 100L;
        }

        RegisteredOrder oldVersion = new RegisteredOrder("era1_p3_b1_candidate", "era1_c4_public_furnace_relay",
                WORLD, X, Y, Z, "team-qa", REP, Set.of(REP, MEMBER), Era1C4VanillaFurnacePolicy.recipe("IRON_ORE", "IRON_INGOT"), true);
        check(!oldVersion.isValid(), "old frozen candidate version cannot use vanilla route");
        Tracker versionGate = new Tracker();
        Decision rejected = versionGate.recheckOrArm(arm(oldVersion, REP, "IRON_ORE", 8, "", 0, "COAL", 1, 50_000L, 0, true));
        eq(Code.INVALID_ORDER, rejected.code(), "old version arm refused");
        eq(0, versionGate.activeSessions(), "old version leaves no session");
    }

    private static void singleUseVerifiedOrderAndLedgerReceipt() {
        RegisteredOrder order = order("IRON_ORE", "IRON_INGOT");
        Tracker tracker = new Tracker();
        armAndSmeltAll(tracker, order, "mutex", 60_000L);
        Decision verified = tracker.observeExtract(extract("mutex-final-token-A", MEMBER, "IRON_INGOT", 8, 60_100L));
        eq(Code.VERIFIED, verified.code(), "first complete chain verified once");
        check(verified.verified().isPresent(), "verified present");
        String receipt = verified.verified().get().ledgerEventId();
        eq("c4:teamorder:vanilla_public_furnace:mutex-final-token-A", receipt, "ledger receipt uses independent final extract token");
        check(receipt.length() <= 128, "ledger receipt within ledger key length");
        Decision replay = tracker.observeExtract(extract("mutex-final-token-B", MEMBER, "IRON_INGOT", 8, 60_101L));
        eq(Code.INVALIDATION, replay.code(), "verified session removed; replay cannot verify second time");
        check(replay.verified().isEmpty(), "never emits a second VerifiedOrder for same session");

        Tracker other = new Tracker();
        armAndSmeltAll(other, order, "other", 61_000L);
        Decision second = other.observeExtract(extract("other-final-token", MEMBER2, "IRON_INGOT", 8, 61_100L));
        eq(Code.VERIFIED, second.code(), "independent fresh session can produce its own token");
        check(second.verified().isPresent(), "fresh verified present");
        check(!receipt.equals(second.verified().get().ledgerEventId()), "independent token gives distinct ledger receipt");
        // Electric Furnace route and same c4_team_furnace_order target mutual exclusion remain on the unchanged
        // Era1C4Engine.onVanillaFurnaceOrderVerified + existing Era1BalanceCandidateV2Test ledger assertions.
    }

    private static void armAndSmeltAll(Tracker tracker, RegisteredOrder order, String prefix, long t) {
        eq(Code.ARMED, tracker.recheckOrArm(arm(order, REP, order.recipe().input(), 8, "", 0, "COAL", 1, t, 0, true)).code(),
                prefix + " arm");
        for (int i = 1; i <= 8; i++) {
            Decision d = tracker.observeSmelt(smelt(order, prefix + "-s-" + i,
                    order.recipe().input(), order.recipe().output(), 1, 1, t + i));
            eq(Code.PROGRESS, d.code(), prefix + " smelt " + i);
            eq(i, d.observedBatches(), prefix + " batches " + i);
        }
    }

    private static RegisteredOrder order(String input, String output) {
        Recipe recipe = Era1C4VanillaFurnacePolicy.recipe(input, output);
        check(recipe != null, "test recipe must be allowed: " + input + "->" + output);
        return new RegisteredOrder(Era1C4VanillaFurnacePolicy.CANDIDATE_VERSION,
                "era1_c4_public_furnace_relay", WORLD, X, Y, Z, "team-qa", REP,
                Set.of(REP, MEMBER, MEMBER2), recipe, true);
    }

    private static ArmRequest arm(RegisteredOrder order, UUID actor,
                                  String input, int inputAmount, String output, int outputAmount,
                                  String fuel, int fuelAmount, long epochMs, int activeBurnTicks, boolean survival) {
        return new ArmRequest(order, actor, WORLD, X, Y, Z, "FURNACE", true,
                input, inputAmount, output, outputAmount, fuel, fuelAmount, epochMs, activeBurnTicks, survival);
    }

    private static SmeltObservation smelt(RegisteredOrder order, String token,
                                          String sourceMaterial, String resultMaterial,
                                          int sourceAmount, int resultAmount, long epochMs) {
        return new SmeltObservation(token, WORLD, X, Y, Z, sourceMaterial, sourceAmount, resultMaterial, resultAmount, epochMs);
    }

    private static ExtractObservation extract(String token, UUID player, String material, int amount, long epochMs) {
        return new ExtractObservation(token, player, WORLD, X, Y, Z, material, amount, epochMs);
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static void eq(Object expected, Object actual, String message) {
        checks++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
        }
    }
}
