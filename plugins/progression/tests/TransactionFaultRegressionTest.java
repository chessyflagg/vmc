package io.wasteland.progression;

import io.wasteland.progression.MenuPolicy.*;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;

/**
 * Transactional fault-isolation regression suite for WastelandProgression 0.7.0-p0-candidate:
 * 1. Debit succeeded -> commit failed: problem() halts campaign, pending tx survives restart, no double credit.
 * 2. Reward claim failed (mid-delivery or post-delivery commit): problem() halts campaign, IN_FLIGHT persists,
 *    no duplicate reward issuance on retry (both CampaignLedger & ExpansionLedger).
 * 3. Ledger disk write IOException: problem() halts campaign, ledger marks fault/blocked, prior committed state
 *    survives cleanly on disk with zero corruption or stale temp files.
 * 4. Advance exception triggers problem(), while IllegalArgumentException and pure UI/external-plugin failures
 *    degrade locally without invoking problem().
 */
public final class TransactionFaultRegressionTest {
    private static int passed = 0;
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final String PLAYER_A = "11111111-1111-4111-8111-111111111111";
    private static final String PLAYER_B = "22222222-2222-4222-8222-222222222222";

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    private static Object defaultReturn(Class<?> rt) {
        if (rt == boolean.class) return false;
        if (rt == int.class) return 0;
        if (rt == long.class) return 0L;
        if (rt == double.class) return 0.0;
        if (rt == float.class) return 0f;
        return null;
    }

    private static final class MockPlayer {
        final UUID id;
        final String name;
        final List<String> messages = new ArrayList<>();
        boolean closedCalled;
        Inventory top;
        InventoryView view;
        final PlayerInventory invProxy;
        Player proxy;

        MockPlayer(UUID id, String name) {
            this.id = id;
            this.name = name;
            this.invProxy = (PlayerInventory) Proxy.newProxyInstance(
                    PlayerInventory.class.getClassLoader(),
                    new Class<?>[]{PlayerInventory.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "getSize" -> 36;
                        case "getType" -> InventoryType.PLAYER;
                        default -> defaultReturn(m.getReturnType());
                    });
            this.proxy = (Player) Proxy.newProxyInstance(
                    Player.class.getClassLoader(),
                    new Class<?>[]{Player.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "getUniqueId" -> id;
                        case "getName" -> name;
                        case "isOnline" -> true;
                        case "hasPermission" -> true;
                        case "sendMessage" -> {
                            if (a != null && a.length > 0 && a[0] != null) {
                                messages.add(a[0] instanceof Component c ? PLAIN.serialize(c) : String.valueOf(a[0]));
                            }
                            yield null;
                        }
                        case "openInventory" -> {
                            if (a != null && a.length == 1 && a[0] instanceof Inventory inv) {
                                top = inv;
                                view = mockView(this.proxy, inv, invProxy);
                                yield view;
                            }
                            yield view;
                        }
                        case "getOpenInventory" -> view;
                        case "closeInventory" -> {
                            closedCalled = true;
                            top = mockInv(null, 9);
                            view = mockView(this.proxy, top, invProxy);
                            yield null;
                        }
                        case "equals" -> p == a[0];
                        case "hashCode" -> System.identityHashCode(p);
                        default -> defaultReturn(m.getReturnType());
                    });
        }
    }

    private static Inventory mockInv(InventoryHolder holder, int size) {
        return (Inventory) Proxy.newProxyInstance(
                Inventory.class.getClassLoader(),
                new Class<?>[]{Inventory.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getHolder" -> holder;
                    case "getSize" -> size;
                    case "getType" -> InventoryType.CHEST;
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    default -> defaultReturn(m.getReturnType());
                });
    }

    private static InventoryView mockView(Player player, Inventory top, Inventory bottom) {
        return (InventoryView) Proxy.newProxyInstance(
                InventoryView.class.getClassLoader(),
                new Class<?>[]{InventoryView.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getTopInventory" -> top;
                    case "getBottomInventory" -> bottom;
                    case "getPlayer" -> player;
                    case "getType" -> InventoryType.CHEST;
                    case "getInventory" -> ((Integer) a[0]) < top.getSize() ? top : bottom;
                    case "convertSlot" -> { int r = (Integer) a[0]; yield r < top.getSize() ? r : r - top.getSize(); }
                    case "getSlotType" -> InventoryType.SlotType.CONTAINER;
                    default -> defaultReturn(m.getReturnType());
                });
    }

    private static final CampaignMenu.UiBackend NOOP_UI = new CampaignMenu.UiBackend() {
        @Override public Inventory createInventory(InventoryHolder holder, int size, String title) { return mockInv(holder, size); }
        @Override public void setSlot(Inventory inv, int slot, Material mat, String name, List<String> lore) {}
    };

    public static void main(String[] args) throws Exception {
        Path tmp = Path.of(args[0]);
        Files.createDirectories(tmp);
        CampaignPlan plan = CampaignPlan.read(Files.newInputStream(Path.of(args[1])));

        testDonationDebitThenCommitFailure(tmp.resolve("donate-fail"), plan);
        testClaimDeliveryAndCommitFailure(tmp.resolve("claim-fail"), plan);
        testExpansionClaimCrashNoDuplicate(tmp.resolve("exp-claim-fail"));
        testLedgerWriteIoFailure(tmp.resolve("io-fail"), plan);
        testAdvanceAndUiFaultBoundary(tmp.resolve("boundary"), plan);

        System.out.println("TRANSACTION FAULT REGRESSION TESTS TOTAL " + passed + " PASSED");
    }

    private static void testDonationDebitThenCommitFailure(Path dir, CampaignPlan plan) throws Exception {
        Files.createDirectories(dir);
        Path stateFile = dir.resolve("campaign-v3.properties");
        MockPlayer p = new MockPlayer(UUID.fromString(PLAYER_A), "Alpha");
        AtomicBoolean faulted = new AtomicBoolean(false);
        AtomicInteger playerInventoryPlanks = new AtomicInteger(64);
        String txId = UUID.randomUUID().toString();

        try (CampaignLedger ledger = new CampaignLedger(stateFile, plan)) {
            boolean ok = WastelandProgression.runCampaignTx(p.proxy, () -> {
                var d = ledger.reserve(txId, PLAYER_A, "Alpha", "c1_wood", 16).orElseThrow();
                // Simulate player inventory debit succeeded
                playerInventoryPlanks.addAndGet(-d.amount());
                // Simulate commit failure after debit (e.g. saveData/resolveDonation failure)
                throw new IllegalStateException("donation commit missing");
            }, ex -> faulted.set(true));

            check(!ok, "debit-then-commit-failure returns false (halted)");
            check(faulted.get(), "debit-then-commit-failure invokes problem()");
            check(p.closedCalled, "debit-then-commit-failure closes menu");
            check(p.messages.stream().anyMatch(s -> s.contains("世界任务暂停")), "player informed campaign paused");
            check(playerInventoryPlanks.get() == 48, "simulated debit occurred before failure");
            check(ledger.pending().isPresent() && ledger.pending().get().tx().equals(txId), "pending donation retained in memory");
            check(ledger.count("c1_wood") == 0, "uncommitted donation not pre-credited");
            check(ledger.reserve(UUID.randomUUID().toString(), PLAYER_B, "Beta", "c1_wood", 10).isEmpty(),
                    "pending donation blocks all subsequent donations");
        }

        // Simulate server restart: reload ledger from disk
        try (CampaignLedger reloaded = new CampaignLedger(stateFile, plan)) {
            var pend = reloaded.pending().orElseThrow();
            check(pend.tx().equals(txId) && pend.player().equals(PLAYER_A) && pend.goal().equals("c1_wood") && pend.amount() == 16,
                    "pending donation survives restart with exact fields");
            check(reloaded.blocked(), "reloaded ledger remains blocked while tx pending");
            // Console reconciles debited=true
            check(reloaded.resolveDonation(txId, true), "console resolve-donation debited succeeds once");
            check(reloaded.count("c1_wood") == 16 && reloaded.contribution("c1_wood", PLAYER_A) == 16,
                    "reconciled donation credited exactly once");
            check(!reloaded.resolveDonation(txId, true), "duplicate resolve-donation rejected");
            check(reloaded.pending().isEmpty() && !reloaded.blocked(), "ledger clean after reconciliation");
        }
    }

    private static void testClaimDeliveryAndCommitFailure(Path dir, CampaignPlan plan) throws Exception {
        Files.createDirectories(dir);
        Path stateFile = dir.resolve("campaign-v3.properties");
        MockPlayer p = new MockPlayer(UUID.fromString(PLAYER_A), "Alpha");

        // Complete Chapter 1 so Player A earns receipt c1 = AVAILABLE
        try (CampaignLedger ledger = new CampaignLedger(stateFile, plan)) {
            for (var g : plan.chapter(1).goals()) {
                if (g.donation()) {
                    var d = ledger.reserve(UUID.randomUUID().toString(), PLAYER_A, "Alpha", g.key(), g.target()).orElseThrow();
                    check(ledger.resolveDonation(d.tx(), true), "seed " + g.key());
                } else {
                    check(ledger.credit(new CampaignLedger.Credit(PLAYER_A, "Alpha", g.key(), UUID.randomUUID().toString(), g.target())) == g.target(),
                            "seed " + g.key());
                }
            }
            check(ledger.done(1) && ledger.receipt("c1", PLAYER_A).equals("AVAILABLE"), "chapter 1 reward AVAILABLE");

            // Subcase 1: beginClaim persists IN_FLIGHT, then delivery fails -> problem() fires, no duplicate claim!
            AtomicBoolean faulted1 = new AtomicBoolean(false);
            p.closedCalled = false;
            boolean ok1 = WastelandProgression.runCampaignTx(p.proxy, () -> {
                check(ledger.beginClaim("c1", PLAYER_A), "beginClaim marks IN_FLIGHT");
                throw new IllegalStateException("reward delivery uncertain");
            }, ex -> faulted1.set(true));
            check(!ok1 && faulted1.get() && p.closedCalled, "claim delivery failure triggers problem() and closes menu");
            check(ledger.receipt("c1", PLAYER_A).equals("IN_FLIGHT"), "receipt stays IN_FLIGHT after delivery failure");
            check(!ledger.available(PLAYER_A).contains("c1"), "IN_FLIGHT receipt excluded from available list");
            check(!ledger.beginClaim("c1", PLAYER_A), "retry claim blocked while IN_FLIGHT (no duplicate reward)");
        }

        // Restart check: IN_FLIGHT survives restart, retry still blocked; console resolves not-delivered -> AVAILABLE
        try (CampaignLedger reloaded = new CampaignLedger(stateFile, plan)) {
            check(reloaded.receipt("c1", PLAYER_A).equals("IN_FLIGHT"), "IN_FLIGHT receipt survives restart");
            check(!reloaded.beginClaim("c1", PLAYER_A), "post-restart retry claim blocked while IN_FLIGHT");
            check(reloaded.resolveClaim("c1", PLAYER_A, false), "console resolve-claim not-delivered restores AVAILABLE");
            check(reloaded.receipt("c1", PLAYER_A).equals("AVAILABLE"), "receipt restored to AVAILABLE");

            // Subcase 2: delivery succeeded, then post-delivery commit fails (IOException) -> problem() fires, no duplicate reward!
            AtomicBoolean faulted2 = new AtomicBoolean(false);
            AtomicInteger deliveredCount = new AtomicInteger(0);
            boolean ok2 = WastelandProgression.runCampaignTx(p.proxy, () -> {
                if (!reloaded.beginClaim("c1", PLAYER_A)) return;
                deliveredCount.incrementAndGet();
                throw new IOException("disk commit interrupted after delivery");
            }, ex -> faulted2.set(true));
            check(!ok2 && faulted2.get() && deliveredCount.get() == 1, "post-delivery commit failure triggers problem()");
            check(reloaded.receipt("c1", PLAYER_A).equals("IN_FLIGHT"), "receipt stays IN_FLIGHT after commit failure");
            check(!reloaded.beginClaim("c1", PLAYER_A), "second claim attempt cannot re-issue delivered reward");
        }

        // Restart check after Subcase 2: console resolves delivered=true -> DONE permanently
        try (CampaignLedger finalLedger = new CampaignLedger(stateFile, plan)) {
            check(finalLedger.receipt("c1", PLAYER_A).equals("IN_FLIGHT"), "Subcase 2 IN_FLIGHT survives restart");
            check(finalLedger.resolveClaim("c1", PLAYER_A, true), "console resolve-claim delivered marks DONE");
            check(finalLedger.receipt("c1", PLAYER_A).equals("DONE"), "receipt settled DONE");
            check(!finalLedger.beginClaim("c1", PLAYER_A), "DONE receipt can never be re-claimed");
            check(!finalLedger.resolveClaim("c1", PLAYER_A, true), "duplicate resolve-claim rejected");
        }
    }

    private static void testExpansionClaimCrashNoDuplicate(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path expFile = dir.resolve("expansion.properties");
        long now = 1_800_000_000_000L;
        var g = new ExpansionLedger.Goal("iron", "donate", "IRON_INGOT", 4);
        var cycle = new ExpansionLedger.Cycle("week-fault", "FaultTest", "weekly", now - 1000, now + 100_000, 0, "BREAD", 4, List.of(g));

        ExpansionLedger db = new ExpansionLedger(expFile);
        check(db.create(cycle), "expansion cycle created");
        var res = db.reserve(cycle, g, PLAYER_A, 4, now, 0).orElseThrow();
        check(db.resolve(res.id(), true) && db.complete(cycle), "expansion cycle completed");

        var claimTx = db.beginClaim(cycle, PLAYER_A, now).orElseThrow();
        check(db.receipt(cycle, PLAYER_A).equals("IN_FLIGHT"), "expansion claim IN_FLIGHT persisted");

        // Reload after simulated crash before resolve
        ExpansionLedger reloaded = new ExpansionLedger(expFile);
        check(reloaded.pending().isPresent() && reloaded.pending().get().id().equals(claimTx.id()),
                "expansion pending claim survives restart");
        check(reloaded.receipt(cycle, PLAYER_A).equals("IN_FLIGHT"), "expansion IN_FLIGHT survives restart");
        check(reloaded.beginClaim(cycle, PLAYER_A, now).isEmpty(), "expansion retry claim blocked while IN_FLIGHT");
        check(reloaded.resolve(claimTx.id(), true), "expansion console resolve marks DONE");
        check(reloaded.receipt(cycle, PLAYER_A).equals("DONE"), "expansion receipt DONE");
        check(reloaded.beginClaim(cycle, PLAYER_A, now).isEmpty(), "expansion DONE receipt cannot be re-claimed");
    }

    private static void testLedgerWriteIoFailure(Path dir, CampaignPlan plan) throws Exception {
        Files.createDirectories(dir);
        Path stateFile = dir.resolve("campaign-v3.properties");
        MockPlayer p = new MockPlayer(UUID.fromString(PLAYER_A), "Alpha");

        try (CampaignLedger ledger = new CampaignLedger(stateFile, plan)) {
            var d1 = ledger.reserve(UUID.randomUUID().toString(), PLAYER_A, "Alpha", "c1_wood", 10).orElseThrow();
            check(ledger.resolveDonation(d1.tx(), true), "initial commit c1_wood=10");

            // Force a real IOException during atomic persist:
            // On Windows, holding an exclusive FileLock on the target file makes ATOMIC_MOVE fail with AccessDeniedException.
            // (On POSIX where rename over locked file succeeds, also verify via non-empty directory obstruction fallback if needed.)
            AtomicBoolean faulted = new AtomicBoolean(false);
            boolean ioFailed = false;
            try (FileChannel targetCh = FileChannel.open(stateFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
                 FileLock targetLock = targetCh.lock()) {
                boolean ok = WastelandProgression.runCampaignTx(p.proxy, () -> {
                    ledger.reserve(UUID.randomUUID().toString(), PLAYER_A, "Alpha", "c1_wood", 5);
                }, ex -> {
                    if (ex instanceof IOException) faulted.set(true);
                });
                ioFailed = !ok && faulted.get();
            }
            check(ioFailed, "real ledger disk write IOException triggers problem()");
            check(ledger.blocked(), "CampaignLedger enters fault/blocked after write IOException");
            check(ledger.count("c1_wood") == 10 && ledger.pending().isEmpty(),
                    "failed ledger write leaves in-memory state uncorrupted");

            // Subsequent mutation attempt on faulted ledger must be rejected
            check(ledger.reserve(UUID.randomUUID().toString(), PLAYER_A, "Alpha", "c1_wood", 1).isEmpty(),
                    "faulted ledger blocks further reserve");
            boolean threwOnCommit = false;
            try { ledger.pause(true); } catch (IllegalStateException expected) { threwOnCommit = true; }
            check(threwOnCommit, "faulted ledger refuses commit");
        }

        // Verify disk file still cleanly reloadable with prior committed state and no leftover .tmp files
        try (var stream = Files.list(dir)) {
            long tmpCount = stream.filter(x -> x.getFileName().toString().endsWith(".tmp")).count();
            check(tmpCount == 0, "no leftover .tmp files after write IOException");
        }
        try (CampaignLedger reloaded = new CampaignLedger(stateFile, plan)) {
            check(reloaded.count("c1_wood") == 10 && reloaded.pending().isEmpty() && !reloaded.blocked(),
                    "disk ledger retains exact prior valid state after failed write");
        }

        // ExpansionLedger write IOException check
        Path expFile = dir.resolve("expansion.properties");
        ExpansionLedger expDb = new ExpansionLedger(expFile);
        long now = 1_800_000_000_000L;
        var g = new ExpansionLedger.Goal("wood", "donate", "OAK_PLANKS", 8);
        var c1 = new ExpansionLedger.Cycle("week-ok", "OkCycle", "weekly", now - 1000, now + 100_000, 0, "BREAD", 2, List.of(g));
        var c2 = new ExpansionLedger.Cycle("week-fail", "FailCycle", "weekly", now - 1000, now + 100_000, 0, "BREAD", 2, List.of(g));
        check(expDb.create(c1), "expansion initial cycle committed");
        boolean expIoThrew = false;
        try (FileChannel expCh = FileChannel.open(expFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileLock expLock = expCh.lock()) {
            try { expDb.create(c2); } catch (IOException expected) { expIoThrew = true; }
        }
        check(expIoThrew && expDb.paused(), "ExpansionLedger marks fault/paused on write IOException");
        ExpansionLedger expReloaded = new ExpansionLedger(expFile);
        check(expReloaded.cycle("week-ok").isPresent() && expReloaded.cycle("week-fail").isEmpty(),
                "ExpansionLedger preserves prior committed state on disk after write failure");
    }

    private static void testAdvanceAndUiFaultBoundary(Path dir, CampaignPlan plan) throws Exception {
        Files.createDirectories(dir);
        Path stateFile = dir.resolve("campaign-v3.properties");
        MockPlayer p = new MockPlayer(UUID.fromString(PLAYER_A), "Alpha");
        Queue<Runnable> queue = new ArrayDeque<>();
        AtomicBoolean problemCalled = new AtomicBoolean(false);

        try (CampaignLedger ledger = new CampaignLedger(stateFile, plan)) {
            HandbookController.Gateway gw = new HandbookController.Gateway() {
                @Override
                public HandbookSnapshot collect(Player player, boolean forceRefresh) {
                    var camp = new HandbookSnapshot.CampaignSummary(
                            0, 0, true, false, true, "NONE", 4, 16, false, true, "", List.of("c1"));
                    return new HandbookSnapshot(camp, HandbookSnapshot.QuestsSummary.unavailable(),
                            HandbookSnapshot.TechSummary.unavailable(), HandbookSnapshot.IntelSummary.empty(),
                            null, false, List.of(), List.of(),
                            new HandbookSnapshot.ToolsSummary(false, false, false, true));
                }
                @Override
                public boolean campaignDonate(Player player, String goalKey, int amount) {
                    return WastelandProgression.runCampaignTx(player, () -> {
                        throw new IllegalArgumentException("数量无效");
                    }, ex -> problemCalled.set(true));
                }
                @Override public boolean campaignReport(Player player, String goalKey) { return true; }
                @Override public boolean campaignClaim(Player player, String receiptId) { return true; }
                @Override
                public boolean campaignAdvance(Player player) {
                    return WastelandProgression.runCampaignTx(player, () -> {
                        throw new IOException("advance ledger write failed");
                    }, ex -> problemCalled.set(true));
                }
                @Override
                public void campaignHistoryText(Player player, int eraZeroBased) {
                    throw new RuntimeException("UI formatting failure");
                }
                @Override public void activityDonate(Player player, String cycleKey, String goalId, int amount) {}
                @Override public void activityReport(Player player, String cycleKey, String goalId) {}
                @Override public void activityClaim(Player player, String cycleKey) {}
                @Override public boolean openOwnedTechBook(Player player) { return false; }
                @Override public boolean isQuestsEnabled() { return false; }
                @Override public Optional<String> lookupLoadedQuestName(String questId) { return Optional.empty(); }
                @Override public void scheduleNextTick(Runnable task) { queue.add(task); }
            };

            HandbookController controller = new HandbookController(ledger, Logger.getLogger("TxSim"), gw, NOOP_UI);

            // 1. Pure UI failure (campaignHistoryText throws RuntimeException) -> local degrade ONLY, problem() NOT called!
            controller.openMenu(p.proxy, Page.HONORS, 0, "", false);
            controller.onInventoryClick(new InventoryClickEvent(p.view, InventoryType.SlotType.CONTAINER, 10, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            while (!queue.isEmpty()) queue.poll().run();
            check(!problemCalled.get(), "pure UI error in honors view NEVER calls problem()");

            // 2. IllegalArgumentException in campaignDonate -> validation message, problem() NOT called, menu stays open!
            controller.openMenu(p.proxy, Page.CHAPTER, 1, "", false);
            controller.onInventoryClick(new InventoryClickEvent(p.view, InventoryType.SlotType.CONTAINER, 10, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            while (!queue.isEmpty()) queue.poll().run();
            check(!problemCalled.get(), "IllegalArgumentException in donate does NOT call problem()");
            check(p.top.getHolder() instanceof CampaignMenu cm && cm.page == Page.CHAPTER, "menu stays open after validation error");

            // 3. IOException in campaignAdvance -> restores original problem() halt & closes menu!
            p.closedCalled = false;
            controller.openMenu(p.proxy, Page.WORLD, 0, "", false);
            controller.onInventoryClick(new InventoryClickEvent(p.view, InventoryType.SlotType.CONTAINER, 49, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            while (!queue.isEmpty()) queue.poll().run();
            check(problemCalled.get() && p.closedCalled, "campaignAdvance IOException restores problem() fault isolation");
        }
    }
}
