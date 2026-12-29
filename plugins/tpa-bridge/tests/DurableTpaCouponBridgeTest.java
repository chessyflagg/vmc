package io.wasteland.tpacoupon;

import io.wasteland.progression.api.AccountEntitlementService;
import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.ConsumeTxState;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * End-to-end pure-Java integration test binding 28's DurableAccountEntitlementBridge + TpaCouponCore
 * to the REAL 25 AccountEntitlementLedger + AccountEntitlementService (cross-restart durable file).
 */
public final class DurableTpaCouponBridgeTest {
    private static int passed = 0;

    private static void check(boolean cond, String name) {
        if (!cond) throw new AssertionError("FAILED: " + name);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Path.of(args.length > 0 ? args[0] : "build/test-tmp");
        Files.createDirectories(tmp);
        Path ledgerFile = tmp.resolve("account-entitlements-v1-" + System.nanoTime() + ".ledger");

        UUID a = TpaCouponCore.offlineUuidForName("QA_P3_Warp1");
        UUID b = TpaCouponCore.offlineUuidForName("QA_P3_Warp2");
        List<String> audits = new ArrayList<>();

        // --- Boot 1: grant via REAL 25 ledger (internal settlement receipt, NO public grant on service!) ---
        AccountEntitlementLedger ledger1 = AccountEntitlementLedger.createNew(ledgerFile);
        ledger1.grantFromVerifiedReceipt("season-p3:c1:tpa-test-grant", a, Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 3L));
        // Confirm no holding cap (add huge valid balance and verify exact arithmetic)
        ledger1.grantFromVerifiedReceipt("season-p3:c1:big-grant", a, Map.of(EntitlementKind.TPA_COOLDOWN_COUPON, 10_000L));

        AccountEntitlementService svc1 = AccountEntitlementService.backedBy(ledger1, id -> id.equals(a) || id.equals(b), () -> true);
        DurableAccountEntitlementBridge bridge1 = new DurableAccountEntitlementBridge(() -> svc1, audits::add);
        TpaCouponCore core1 = new TpaCouponCore(bridge1);

        check(bridge1.isServiceAvailable(), "service available");
        check(bridge1.getAvailableBalance(a) == 10_003L, "no holding cap (10003 available)");
        check(bridge1.getReservedBalance(a) == 0L, "0 reserved initially");

        // 1. Happy path: reserve -> track -> teleport -> next-tick COMPLETED -> commit once
        var n1 = core1.maybeIssuePromptNonce(a, b, "QA_P3_Warp2", 60, true, false, true, 1_000L);
        var d1 = core1.consumeAndReserve(n1.token(), a, b, true, false, true, true, 1_100L);
        check(d1.status() == TpaCouponCore.TokenConsumeStatus.PROCEED_USE_COUPON, "reserved from real ledger");
        check(bridge1.getAvailableBalance(a) == 10_002L && bridge1.getReservedBalance(a) == 1L, "balance split 10002/1");

        Object s1 = new Object();
        core1.afterNativeExecute(d1.txId(), a, b, null, 1_100L, false, true,
                new TpaCouponCore.RequestIdentity(new Object(), a, b, 1_105L, 61_105L, false));
        check(core1.markTeleportSeen(a, s1, a, b, true, true, "w", "w", "w", 10, 64, 10, 10, 64, 10), "teleport seen");
        var f1 = core1.confirmArrivalNextTick(a, TpaCouponCore.NativeSessionState.COMPLETED, true, "w", 10, 64, 10);
        check(f1.state() == TpaCouponCore.TrackState.COMMITTED, "committed to real ledger");
        check(bridge1.getAvailableBalance(a) == 10_002L && bridge1.getReservedBalance(a) == 0L, "single charge persisted");

        // 2. Deny / cancel before teleport -> durable release
        var n2 = core1.maybeIssuePromptNonce(a, b, "QA_P3_Warp2", 60, true, false, true, 10_000L);
        var d2 = core1.consumeAndReserve(n2.token(), a, b, true, false, true, true, 10_100L);
        core1.afterNativeExecute(d2.txId(), a, b, null, 10_100L, false, true,
                new TpaCouponCore.RequestIdentity(new Object(), a, b, 10_105L, 70_105L, false));
        var f2 = core1.releaseIfBeforeTeleport(a, "target_denied");
        check(f2 != null && f2.state() == TpaCouponCore.TrackState.RELEASED, "released in real ledger");
        check(bridge1.getAvailableBalance(a) == 10_002L && bridge1.getReservedBalance(a) == 0L, "balance restored");

        // 3. Shutdown while request active -> stays durably PENDING in 21 ledger (no discard, no blind charge)
        var n3 = core1.maybeIssuePromptNonce(a, b, "QA_P3_Warp2", 60, true, false, true, 20_000L);
        var d3 = core1.consumeAndReserve(n3.token(), a, b, true, false, true, true, 20_100L);
        core1.afterNativeExecute(d3.txId(), a, b, null, 20_100L, false, true,
                new TpaCouponCore.RequestIdentity(new Object(), a, b, 20_105L, 80_105L, false));
        core1.markAllActiveAmbiguousOnShutdown();
        check(audits.stream().anyMatch(m -> m.contains(d3.txId()) && m.contains("PENDING_AMBIGUOUS")), "audit logged ambiguous tx");
        ledger1.close();

        // --- Boot 2 (simulated cold restart): reload real durable file ---
        AccountEntitlementLedger ledger2 = AccountEntitlementLedger.openExisting(ledgerFile);
        AccountEntitlementService svc2 = AccountEntitlementService.backedBy(ledger2, id -> id.equals(a) || id.equals(b), () -> true);
        DurableAccountEntitlementBridge bridge2 = new DurableAccountEntitlementBridge(() -> svc2, audits::add);

        check(bridge2.getAvailableBalance(a) == 10_001L, "after restart: 10001 available");
        check(bridge2.getReservedBalance(a) == 1L, "after restart: 1 still durably reserved");
        var tx3 = ledger2.consumeTx(d3.txId());
        check(tx3.isPresent() && tx3.get().state() == ConsumeTxState.PENDING, "ambiguous tx durably PENDING across restart");
        var tx1 = ledger2.consumeTx(d1.txId());
        check(tx1.isPresent() && tx1.get().state() == ConsumeTxState.COMMITTED, "committed tx persisted across restart");
        var tx2 = ledger2.consumeTx(d2.txId());
        check(tx2.isPresent() && tx2.get().state() == ConsumeTxState.RELEASED, "released tx persisted across restart");

        // 4. Reject non-TPA kind or amount != 1 on bridge
        var badKind = bridge2.reserve("bad-1", a, "era_coord_coupon", 1L, "bad");
        check(badKind.status() == TpaCouponEntitlementPort.OpStatus.ERROR_AMBIGUOUS, "reject non-TPA kind");
        var badAmt = bridge2.reserve("bad-2", a, TpaCouponEntitlementPort.COUPON_TYPE, 2L, "bad");
        check(badAmt.status() == TpaCouponEntitlementPort.OpStatus.ERROR_AMBIGUOUS, "reject amount != 1");

        // 5. Service unavailable -> fail closed cleanly (normal /tpa stays untouched)
        DurableAccountEntitlementBridge down = new DurableAccountEntitlementBridge(() -> null, audits::add);
        check(!down.isServiceAvailable(), "null service unavailable");
        check(down.getAvailableBalance(a) == 0L, "null service returns 0 available");
        check(down.reserve("down-1", a, TpaCouponEntitlementPort.COUPON_TYPE, 1L, "test").status()
                == TpaCouponEntitlementPort.OpStatus.ERROR_AMBIGUOUS, "null service fails closed on reserve");

        ledger2.close();
        System.out.println("PASS: " + passed + " durable bridge integration assertions");
    }
}
