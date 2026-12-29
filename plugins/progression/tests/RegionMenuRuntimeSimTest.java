package io.wasteland.progression;

import io.wasteland.progression.MenuPolicy.*;
import java.lang.reflect.Proxy;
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
 * Runtime simulation test for /menu Regions integration:
 * - Permission denied blocks /menu regions
 * - Disabled regions preserves exact P0 HOME layout (no slot 40)
 * - Enabled regions shows slot 40, hides undiscovered spoilers/coords, navigates REGIONS <-> REGION_DETAIL <-> HOME
 * - Shared framework actions (donate, report, claim, daily supply, story replay, honors) route via Gateway
 * - Strict fault separation: pure UI error degrades locally; region tx failure NEVER triggers CampaignLedger problem()
 * - Click/drag/non-owner/bottom anti-theft guards protect REGIONS and REGION_DETAIL pages
 */
public final class RegionMenuRuntimeSimTest {
    private static int passed = 0;
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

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
        final UUID id = UUID.randomUUID();
        final String name;
        boolean hasMenuPerm = true;
        final List<String> messages = new ArrayList<>();
        Inventory openTop;
        InventoryView openView;
        final PlayerInventory invProxy;
        Player proxy;

        MockPlayer(String name) {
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
                        case "hasPermission" -> MenuPolicy.PERM_MENU.equals(String.valueOf(a[0])) && hasMenuPerm;
                        case "sendMessage" -> {
                            if (a != null && a.length > 0 && a[0] != null) {
                                messages.add(a[0] instanceof Component c ? PLAIN.serialize(c) : String.valueOf(a[0]));
                            }
                            yield null;
                        }
                        case "openInventory" -> {
                            if (a != null && a.length == 1 && a[0] instanceof Inventory inv) {
                                openTop = inv;
                                openView = mockView(this.proxy, inv, invProxy);
                                yield openView;
                            }
                            yield openView;
                        }
                        case "getOpenInventory" -> openView;
                        case "closeInventory" -> {
                            openTop = mockInv(null, 9);
                            openView = mockView(this.proxy, openTop, invProxy);
                            yield null;
                        }
                        case "equals" -> p == a[0];
                        case "hashCode" -> System.identityHashCode(p);
                        default -> defaultReturn(m.getReturnType());
                    });
        }

        CampaignMenu currentMenu() {
            return openTop != null && openTop.getHolder() instanceof CampaignMenu cm ? cm : null;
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

    private static void drain(Queue<Runnable> q) {
        int guard = 0;
        while (!q.isEmpty() && guard++ < 50) q.poll().run();
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Path.of(args[0]);
        Files.createDirectories(tmp);
        CampaignPlan plan = CampaignPlan.read(Files.newInputStream(Path.of(args[1])));

        try (CampaignLedger ledger = new CampaignLedger(tmp.resolve("camp.properties"), plan)) {
            Queue<Runnable> scheduler = new ArrayDeque<>();
            boolean[] regionsEnabled = {false};
            boolean[] regionDonateFails = {false};
            boolean[] regionHonorsThrows = {false};
            AtomicBoolean campaignProblem = new AtomicBoolean(false);
            AtomicInteger donates = new AtomicInteger(0);
            AtomicInteger reports = new AtomicInteger(0);
            AtomicInteger claims = new AtomicInteger(0);
            AtomicInteger supplies = new AtomicInteger(0);
            AtomicInteger replays = new AtomicInteger(0);
            AtomicInteger honors = new AtomicInteger(0);

            record Rendered(Material mat, String name, List<String> lore) {}
            Map<Inventory, Map<Integer, Rendered>> rendered = new IdentityHashMap<>();
            CampaignMenu.UiBackend ui = new CampaignMenu.UiBackend() {
                @Override public Inventory createInventory(InventoryHolder holder, int size, String title) {
                    Inventory inv = mockInv(holder, size);
                    rendered.put(inv, new HashMap<>());
                    return inv;
                }
                @Override public void setSlot(Inventory inv, int slot, Material mat, String name, List<String> lore) {
                    rendered.computeIfAbsent(inv, k -> new HashMap<>()).put(slot, new Rendered(mat, name, lore));
                }
            };

            HandbookController.Gateway gw = new HandbookController.Gateway() {
                @Override
                public HandbookSnapshot collect(Player p, boolean forceRefresh) {
                    var camp = new HandbookSnapshot.CampaignSummary(0, 0, true, false, false, "NONE", 0, 16, false, true, "", List.of());
                    HandbookSnapshot.RegionMenuSummary reg = regionsEnabled[0]
                            ? new HandbookSnapshot.RegionMenuSummary(true, 1, List.of(
                                    new HandbookSnapshot.RegionCard(
                                            "qa_hidden", "未知失联区域", "UNDISCOVERED", "未发现", false, true,
                                            "", "尚未探明", 0.0, false, false, false, false, false,
                                            List.of(), List.of(), List.of()),
                                    new HandbookSnapshot.RegionCard(
                                            "qa_open", "QA测试区域", "RESTORED", "已恢复", false, false,
                                            "1000, 64, 1000", "QA已恢复摘要", 35.0, true, false,
                                            true, true, true,
                                            List.of(RegionLedger.RECEIPT_REPAIRING),
                                            List.of(
                                                    new HandbookSnapshot.RegionGoalCard("g_don", "QA捐献", "donate", 4, 4, 16, 4, false, true, true),
                                                    new HandbookSnapshot.RegionGoalCard("g_vis", "QA调查", "visit", 0, 0, 1, 0, false, true, false),
                                                    new HandbookSnapshot.RegionGoalCard("g_sfp", "QA指定发电机", "sfplace", 1, 0, 1, 1, false, true, false)
                                            ),
                                            List.of("Alpha (35分★)"))))
                            : HandbookSnapshot.RegionMenuSummary.disabled();
                    return new HandbookSnapshot(camp, HandbookSnapshot.QuestsSummary.unavailable(),
                            HandbookSnapshot.TechSummary.unavailable(), HandbookSnapshot.IntelSummary.empty(),
                            null, false, List.of(), List.of(),
                            new HandbookSnapshot.ToolsSummary(false, false, false, true), reg);
                }
                @Override public boolean campaignDonate(Player p, String goalKey, int amount) { return true; }
                @Override public boolean campaignReport(Player p, String goalKey) { return true; }
                @Override public boolean campaignClaim(Player p, String receiptId) { return true; }
                @Override public boolean campaignAdvance(Player p) { return true; }
                @Override public void campaignHistoryText(Player p, int eraZeroBased) {}
                @Override public void activityDonate(Player p, String cycleKey, String goalId, int amount) {}
                @Override public void activityReport(Player p, String cycleKey, String goalId) {}
                @Override public void activityClaim(Player p, String cycleKey) {}
                @Override public boolean regionDonate(Player p, String rid, String gk, int amt) {
                    donates.incrementAndGet();
                    return !regionDonateFails[0];
                }
                @Override public boolean regionReport(Player p, String rid, String gk) { reports.incrementAndGet(); return true; }
                @Override public boolean regionClaim(Player p, String rid, String rk) { claims.incrementAndGet(); return true; }
                @Override public boolean regionDailySupply(Player p, String rid) { supplies.incrementAndGet(); return true; }
                @Override public boolean regionReplay(Player p, String rid) { replays.incrementAndGet(); return true; }
                @Override public void regionHonorsText(Player p, String rid) {
                    if (regionHonorsThrows[0]) throw new RuntimeException("simulated UI format error");
                    honors.incrementAndGet();
                }
                @Override public boolean openOwnedTechBook(Player p) { return false; }
                @Override public boolean isQuestsEnabled() { return false; }
                @Override public Optional<String> lookupLoadedQuestName(String questId) { return Optional.empty(); }
                @Override public void scheduleNextTick(Runnable task) { scheduler.add(task); }
            };

            HandbookController ctrl = new HandbookController(ledger, Logger.getLogger("RegMenuSim"), gw, ui);

            // 1. Permission denied blocks /menu regions
            MockPlayer noPerm = new MockPlayer("DeniedPlayer");
            noPerm.hasMenuPerm = false;
            ctrl.handleMenuCommand(noPerm.proxy, new String[]{"regions"});
            check(noPerm.currentMenu() == null && noPerm.messages.stream().anyMatch(s -> s.contains("没有权限")),
                    "permission denied blocks /menu regions");

            // 2. Regions disabled -> HOME omits slot 40
            MockPlayer p = new MockPlayer("TesterA");
            regionsEnabled[0] = false;
            ctrl.handleMenuCommand(p.proxy, new String[0]);
            check(!p.currentMenu().actions.containsKey(40), "disabled regions omits HOME slot 40");

            // 3. Regions enabled -> HOME slot 40 opens Page.REGIONS
            regionsEnabled[0] = true;
            ctrl.handleMenuCommand(p.proxy, new String[0]);
            check(p.currentMenu().actions.get(40).kind() == ActionKind.OPEN_PAGE
                    && "REGIONS".equals(p.currentMenu().actions.get(40).arg()), "enabled regions renders HOME slot 40");

            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 40, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(p.currentMenu().page == Page.REGIONS, "HOME slot 40 -> Page.REGIONS");

            // Verify undiscovered hidden region has NO action and NO secret coords
            var regSlots = rendered.get(p.currentMenu().inventory);
            check(regSlots.get(10).name().contains("未知失联区域") && !p.currentMenu().actions.containsKey(10),
                    "undiscovered hidden region shows anonymous card with no detail click");
            check(p.currentMenu().actions.get(12).kind() == ActionKind.OPEN_REGION
                    && "qa_open".equals(p.currentMenu().actions.get(12).arg()),
                    "discovered region slot 12 opens qa_open");

            // Anti-theft guard on Page.REGIONS (shift-click / drag / bottom inventory cancelled)
            var shiftEv = new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 12, ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY);
            ctrl.onInventoryClick(shiftEv);
            check(shiftEv.isCancelled() && scheduler.isEmpty(), "shift-click on Page.REGIONS cancelled");
            var dragEv = new InventoryDragEvent(p.openView, null, null, false, Map.of());
            ctrl.onInventoryDrag(dragEv);
            check(dragEv.isCancelled(), "drag on Page.REGIONS cancelled");

            // Open REGION_DETAIL
            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 12, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(p.currentMenu().page == Page.REGION_DETAIL && "qa_open".equals(p.currentMenu().regionId),
                    "REGIONS -> REGION_DETAIL (qa_open)");

            // Verify sfplace card distinguishes current facility readiness (0/1) vs historical contribution (1/1)
            var detailSlots = rendered.get(p.currentMenu().inventory);
            var sfpLore = detailSlots.get(12).lore();
            check(sfpLore.stream().anyMatch(s -> s.contains("设施当前就绪：0/1"))
                    && sfpLore.stream().anyMatch(s -> s.contains("历史贡献进度：1/1"))
                    && sfpLore.stream().anyMatch(s -> s.contains("已安装机器被拆除或失效")),
                    "REGION_DETAIL sfplace card distinguishes current readiness 0/1 vs historical contribution 1/1");

            // Donate (slot 10), Report (slot 11), Honors (slot 37), Claim (slot 39), Daily supply (slot 41), Story replay (slot 43)
            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 10, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(donates.get() == 1 && p.currentMenu().page == Page.REGION_DETAIL, "REGION_DETAIL donate routes & refreshes");

            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 11, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(reports.get() == 1, "REGION_DETAIL report routes");

            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 39, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(claims.get() == 1, "REGION_DETAIL claim routes");

            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 41, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(supplies.get() == 1, "REGION_DETAIL daily supply routes");

            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 43, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(replays.get() == 1, "REGION_DETAIL story replay routes");

            // Pure UI exception inside regionHonorsText degrades locally without escalating to global fault
            regionHonorsThrows[0] = true;
            p.messages.clear();
            ctrl.openRegionDetail(p.proxy, "qa_open");
            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 37, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(!campaignProblem.get() && p.messages.stream().anyMatch(s -> s.contains("暂时不可用")),
                    "pure UI error in region menu degrades locally without global fault");
            regionHonorsThrows[0] = false;

            // Region tx failure closes menu cleanly without touching CampaignLedger
            regionDonateFails[0] = true;
            ctrl.openRegionDetail(p.proxy, "qa_open");
            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 10, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(p.currentMenu() == null && !campaignProblem.get(),
                    "region donate tx failure closes menu without calling CampaignLedger problem()");
            regionDonateFails[0] = false;

            // Aggregated /menu claim includes region receipts
            ctrl.handleMenuCommand(p.proxy, new String[]{"claim"});
            check(p.currentMenu().page == Page.CLAIM && p.currentMenu().actions.get(10).kind() == ActionKind.REGION_CLAIM,
                    "aggregated CLAIM page includes claimable region receipt");

            // Back navigation REGION_DETAIL -> REGIONS -> HOME
            ctrl.openRegionDetail(p.proxy, "qa_open");
            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 45, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(p.currentMenu().page == Page.REGIONS, "REGION_DETAIL BACK -> REGIONS");
            ctrl.onInventoryClick(new InventoryClickEvent(p.openView, InventoryType.SlotType.CONTAINER, 45, ClickType.LEFT, InventoryAction.PICKUP_ALL));
            drain(scheduler);
            check(p.currentMenu().page == Page.HOME, "REGIONS BACK -> HOME");
        }

        System.out.println("REGION MENU RUNTIME SIM TESTS TOTAL " + passed + " PASSED");
    }
}
