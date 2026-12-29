package io.wasteland.progression;

import io.wasteland.progression.MenuPolicy.*;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.*;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.command.CommandExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.plugin.Plugin;

/**
 * P3-0A / P3-A Positive & Negative Regression Tests for:
 * - M1: /wq GUI bypass blocked when wasteland.menu is denied (positive & negative)
 * - M2: Camp granular buttons (wasteland.camp vs tphandler.home vs tphandler.sethome) + Home tools lore
 * - M3: CLAIM_MENU right-click does NOT dispatch CLAIM_INFO when landclaim.info is denied
 * - M4: TASKS nextStory button gated on quests.take / quests.quest
 * - M5: Home & Notices feedback button gated on feedbackAvailable
 * - M6: CHAT_TPA buttons gated on tphandler.tpaccept / tphandler.tpdeny
 * - M7: Claim page WQ_REWARDS gated on p2aRewardsAvailable; Activities empty state gated on expansionAvailable
 * - NonOpCommandTreeFilter: redundant namespace hidden ONLY when short command exists; unique namespaced
 *   command preserved; OP untouched; LandClaim/TPA/Camp untouched; disabled TPHandler roots hidden;
 *   duplicate own aliases hidden only when canonical exists; menu/handbook hidden when wasteland.menu denied
 * - WastelandProgression TabCompleter fixes (case-insensitive, claim prefix, titles none, disabled modules)
 */
public final class P3SecurityRegressionTest {
    private static int passed = 0;
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Path.of(args[0]);
        Path campaignTsv = Path.of(args[1]);
        Files.createDirectories(tmp);

        testM1MenuGateBypass(tmp, campaignTsv);
        testM1MidSessionRevokeClickAndDelayedTick(tmp, campaignTsv);
        testM2CampGranularButtons(tmp, campaignTsv);
        testM2CampExecutorActiveCheck();
        testM3ClaimMenuRightClick(tmp, campaignTsv);
        testM3LandClaimSeparatePermissionSync(tmp, campaignTsv);
        testM4NextStoryPermission(tmp, campaignTsv);
        testM5FeedbackAvailability(tmp, campaignTsv);
        testM6TpaAcceptDenyButtons(tmp, campaignTsv);
        testM7RewardsAndActivitiesAvailability(tmp, campaignTsv);
        testNonOpCommandTreeFilter();
        testWqTabCompletionFixes();

        System.out.println("P3 SECURITY REGRESSION TESTS TOTAL " + passed + " PASSED");
    }

    // ---------- minimal mock harness (matches HandbookRuntimeSimTest pattern) ----------
    private static final class MockPlayer {
        final UUID id = UUID.randomUUID();
        final String name;
        final Map<String, Boolean> perms = new HashMap<>();
        final List<String> messages = new ArrayList<>();
        final List<String> commandsRun = new ArrayList<>();
        Inventory openTop;
        InventoryView openView;
        Player proxy;
        final PlayerInventory invProxy;

        MockPlayer(String name) {
            this.name = name;
            this.invProxy = (PlayerInventory) Proxy.newProxyInstance(
                    PlayerInventory.class.getClassLoader(),
                    new Class<?>[]{PlayerInventory.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "firstEmpty" -> 0;
                        case "getSize" -> 36;
                        case "getContents", "getStorageContents" -> new ItemStack[36];
                        case "getType" -> InventoryType.PLAYER;
                        default -> defVal(m.getReturnType());
                    });
            this.proxy = (Player) Proxy.newProxyInstance(
                    Player.class.getClassLoader(),
                    new Class<?>[]{Player.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "getUniqueId" -> id;
                        case "getName" -> name;
                        case "isOnline" -> true;
                        case "isOp" -> false;
                        case "hasPermission" -> {
                            String perm = String.valueOf(a[0]);
                            yield perms.getOrDefault(perm, perm.equals(MenuPolicy.PERM_MENU));
                        }
                        case "sendMessage" -> {
                            if (a != null && a.length > 0 && a[0] != null) {
                                messages.add(a[0] instanceof Component c ? PLAIN.serialize(c) : String.valueOf(a[0]));
                            }
                            yield null;
                        }
                        case "performCommand" -> {
                            commandsRun.add(String.valueOf(a[0]));
                            yield true;
                        }
                        case "getInventory" -> invProxy;
                        case "openInventory" -> {
                            if (a != null && a.length == 1 && a[0] instanceof Inventory inv) {
                                openTop = inv;
                                openView = view(this.proxy, inv, invProxy);
                                yield openView;
                            }
                            yield openView;
                        }
                        case "getOpenInventory" -> {
                            if (openView == null) {
                                openTop = inv(null, 9);
                                openView = view(this.proxy, openTop, invProxy);
                            }
                            yield openView;
                        }
                        case "closeInventory" -> {
                            openTop = inv(null, 9);
                            openView = view(this.proxy, openTop, invProxy);
                            yield null;
                        }
                        case "equals" -> p == a[0];
                        case "hashCode" -> System.identityHashCode(p);
                        default -> defVal(m.getReturnType());
                    });
        }

        CampaignMenu menu() {
            return openTop != null && openTop.getHolder() instanceof CampaignMenu cm ? cm : null;
        }
    }

    private static Object defVal(Class<?> rt) {
        if (rt == boolean.class) return false;
        if (rt == int.class) return 0;
        if (rt == long.class) return 0L;
        if (rt == double.class) return 0.0;
        if (rt == float.class) return 0f;
        return null;
    }

    private static Inventory inv(InventoryHolder h, int size) {
        return (Inventory) Proxy.newProxyInstance(Inventory.class.getClassLoader(), new Class<?>[]{Inventory.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getHolder" -> h;
                    case "getSize" -> size;
                    case "getType" -> InventoryType.CHEST;
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    default -> defVal(m.getReturnType());
                });
    }

    private static InventoryView view(Player pl, Inventory top, Inventory bottom) {
        return (InventoryView) Proxy.newProxyInstance(InventoryView.class.getClassLoader(), new Class<?>[]{InventoryView.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getTopInventory" -> top;
                    case "getBottomInventory" -> bottom;
                    case "getPlayer" -> pl;
                    case "getType" -> InventoryType.CHEST;
                    case "getSlotType" -> InventoryType.SlotType.CONTAINER;
                    default -> defVal(m.getReturnType());
                });
    }

    private static final CampaignMenu.UiBackend RECORDING_UI = new CampaignMenu.UiBackend() {
        @Override public Inventory createInventory(InventoryHolder holder, int size, String title) { return inv(holder, size); }
        @Override public void setSlot(Inventory inv, int slot, Material mat, String name, List<String> lore) {}
    };

    private static HandbookSnapshot baseSnap(HandbookSnapshot.QuestsSummary q, HandbookSnapshot.ToolsSummary t, boolean expAvail) {
        return new HandbookSnapshot(
                new HandbookSnapshot.CampaignSummary(0, 0, true, false, false, "NONE", 1, 16, false, true, "", List.of()),
                q,
                HandbookSnapshot.TechSummary.unavailable(),
                HandbookSnapshot.IntelSummary.empty(),
                null,
                expAvail,
                List.of(),
                List.of(),
                t,
                HandbookSnapshot.RegionMenuSummary.disabled()
        );
    }

    private static HandbookController controller(CampaignLedger ledger, HandbookSnapshot snap) {
        return new HandbookController(ledger, Logger.getLogger("P3SecTest"), new HandbookController.Gateway() {
            @Override public HandbookSnapshot collect(Player p, boolean forceRefresh) { return snap; }
            @Override public boolean campaignDonate(Player p, String goalKey, int amount) { return true; }
            @Override public boolean campaignReport(Player p, String goalKey) { return true; }
            @Override public boolean campaignClaim(Player p, String receiptId) { return true; }
            @Override public boolean campaignAdvance(Player p) { return true; }
            @Override public void campaignHistoryText(Player p, int eraZeroBased) {}
            @Override public void activityDonate(Player p, String cycleKey, String goalId, int amount) {}
            @Override public void activityReport(Player p, String cycleKey, String goalId) {}
            @Override public void activityClaim(Player p, String cycleKey) {}
            @Override public boolean openOwnedTechBook(Player p) { return false; }
            @Override public boolean isQuestsEnabled() { return true; }
            @Override public Optional<String> lookupLoadedQuestName(String questId) { return Optional.of("01-失联第一夜"); }
            @Override public void scheduleNextTick(Runnable task) { task.run(); }
        }, RECORDING_UI, () -> 10_000L);
    }

    private static void click(HandbookController ctrl, MockPlayer mp, int slot, ClickType ct) {
        var ev = new InventoryClickEvent(mp.openView, InventoryType.SlotType.CONTAINER, slot, ct, InventoryAction.PICKUP_ALL);
        ctrl.onInventoryClick(ev);
    }

    private static CampaignLedger openLedger(Path tmp, Path campaignTsv, String name) throws Exception {
        CampaignPlan plan = CampaignPlan.read(Files.newInputStream(campaignTsv));
        return new CampaignLedger(tmp.resolve(name + ".properties"), plan);
    }

    // ---------- M1 ----------
    private static void testM1MenuGateBypass(Path tmp, Path campaignTsv) throws Exception {
        try (var ledger = openLedger(tmp, campaignTsv, "m1")) {
            var snap = baseSnap(HandbookSnapshot.QuestsSummary.unavailable(),
                    new HandbookSnapshot.ToolsSummary(true, true, true, true, true, true, true, true, true, true), true);
            var ctrl = controller(ledger, snap);
            var mp = new MockPlayer("QA_P3_Warp1");
            mp.perms.put(MenuPolicy.PERM_MENU, false);

            ctrl.openLegacyPage(mp.proxy, "world", 0);
            check(mp.menu() == null, "M1 neg: /wq world blocked without wasteland.menu");
            check(mp.messages.stream().anyMatch(m -> m.contains("没有权限")), "M1 neg: denial message sent");

            ctrl.openMenu(mp.proxy, Page.REGIONS, 0, "", "", false);
            check(mp.menu() == null, "M1 neg: /wq regions blocked without wasteland.menu");

            mp.perms.put(MenuPolicy.PERM_MENU, true);
            ctrl.openLegacyPage(mp.proxy, "world", 0);
            check(mp.menu() != null && mp.menu().page == Page.WORLD, "M1 pos: /wq world opens when wasteland.menu granted");
        }
    }

    // ---------- M1 fail-closed mid-session revoke (click + delayed tick) ----------
    private static void testM1MidSessionRevokeClickAndDelayedTick(Path tmp, Path campaignTsv) throws Exception {
        try (var ledger = openLedger(tmp, campaignTsv, "m1revoke")) {
            var snap = baseSnap(HandbookSnapshot.QuestsSummary.unavailable(),
                    new HandbookSnapshot.ToolsSummary(true, true, true, true, true, true, true, true, true, true, true), true);
            List<Runnable> deferred = new ArrayList<>();
            var ctrl = new HandbookController(ledger, Logger.getLogger("P3SecTest"), new HandbookController.Gateway() {
                @Override public HandbookSnapshot collect(Player p, boolean forceRefresh) { return snap; }
                @Override public boolean campaignDonate(Player p, String goalKey, int amount) { return true; }
                @Override public boolean campaignReport(Player p, String goalKey) { return true; }
                @Override public boolean campaignClaim(Player p, String receiptId) { return true; }
                @Override public boolean campaignAdvance(Player p) { return true; }
                @Override public void campaignHistoryText(Player p, int eraZeroBased) {}
                @Override public void activityDonate(Player p, String cycleKey, String goalId, int amount) {}
                @Override public void activityReport(Player p, String cycleKey, String goalId) {}
                @Override public void activityClaim(Player p, String cycleKey) {}
                @Override public boolean openOwnedTechBook(Player p) { return false; }
                @Override public boolean isQuestsEnabled() { return true; }
                @Override public Optional<String> lookupLoadedQuestName(String questId) { return Optional.empty(); }
                @Override public void scheduleNextTick(Runnable task) { deferred.add(task); }
            }, RECORDING_UI, () -> 10_000L);

            // Case A: menu opened while permitted, then wasteland.menu revoked BEFORE click
            var mp = new MockPlayer("QA_P3_Warp1");
            mp.perms.put(MenuPolicy.PERM_MENU, true);
            mp.perms.put("landclaim.menu", true);
            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            check(mp.menu() != null, "M1 revoke-A setup: menu opened");

            mp.perms.put(MenuPolicy.PERM_MENU, false);
            var evA = new InventoryClickEvent(mp.openView, InventoryType.SlotType.CONTAINER, 10, ClickType.LEFT, InventoryAction.PICKUP_ALL);
            ctrl.onInventoryClick(evA);
            check(evA.isCancelled(), "M1 revoke-A neg: click remains cancelled (anti-theft preserved)");
            check(mp.menu() == null, "M1 revoke-A neg: menu closed immediately on revoked click");
            check(deferred.isEmpty() && mp.commandsRun.isEmpty(), "M1 revoke-A neg: no delayed task or command executed");

            // Case B: menu opened & clicked while permitted, then wasteland.menu revoked BEFORE next-tick task runs
            mp.messages.clear();
            mp.perms.put(MenuPolicy.PERM_MENU, true);
            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            var evB = new InventoryClickEvent(mp.openView, InventoryType.SlotType.CONTAINER, 10, ClickType.LEFT, InventoryAction.PICKUP_ALL);
            ctrl.onInventoryClick(evB);
            check(evB.isCancelled() && deferred.size() == 1, "M1 revoke-B setup: click queued for next tick");

            mp.perms.put(MenuPolicy.PERM_MENU, false);
            deferred.removeFirst().run();
            check(mp.menu() == null, "M1 revoke-B neg: delayed task closes menu when wasteland.menu revoked");
            check(mp.commandsRun.isEmpty(), "M1 revoke-B neg: delayed task refuses to execute action");
            check(mp.messages.stream().anyMatch(m -> m.contains("没有权限")), "M1 revoke-B neg: denial message sent");
        }
    }

    // ---------- M2 Camp public executor verification ----------
    private static void testM2CampExecutorActiveCheck() {
        CommandExecutor guardSelf = (s, c, l, a) -> true;
        CommandExecutor campExec = (s, c, l, a) -> true;
        CommandExecutor oldHomeExec = (s, c, l, a) -> true;
        CommandExecutor oldSetExec = (s, c, l, a) -> true;
        ClassLoader guardLoader = campExec.getClass().getClassLoader();
        ClassLoader otherLoader = new ClassLoader(null) {};

        check(HandbookCollector.isCampExecutorActive(true, guardSelf, guardLoader, campExec, campExec, campExec),
                "M2 exec pos: CAMP_READY shared executor active");
        check(!HandbookCollector.isCampExecutorActive(true, guardSelf, guardLoader, campExec, oldHomeExec, oldSetExec),
                "M2 exec neg: CAMP_DISABLED restored TPHandler home/sethome rejected");
        check(!HandbookCollector.isCampExecutorActive(true, guardSelf, guardLoader, guardSelf, guardSelf, guardSelf),
                "M2 exec neg: Guard itself as default executor rejected");
        check(!HandbookCollector.isCampExecutorActive(false, guardSelf, guardLoader, campExec, campExec, campExec),
                "M2 exec neg: disabled Guard rejected");
        check(!HandbookCollector.isCampExecutorActive(true, guardSelf, guardLoader, null, campExec, campExec),
                "M2 exec neg: null camp executor rejected");
        check(!HandbookCollector.isCampExecutorActive(true, guardSelf, otherLoader, campExec, campExec, campExec),
                "M2 exec neg: mismatched classloader executor rejected");
    }

    // ---------- M2 ----------
    private static void testM2CampGranularButtons(Path tmp, Path campaignTsv) throws Exception {
        try (var ledger = openLedger(tmp, campaignTsv, "m2")) {
            // campAvailable=true, campHomePerm=false, campSetPerm=true
            var tools = new HandbookSnapshot.ToolsSummary(true, true, false, false, false, false, true, false, true, false);
            var snap = baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), tools, false);
            var mp = new MockPlayer("QA_P3_Warp1");
            var menu = new CampaignMenu(mp.proxy, ledger, snap, Page.TOOLS, 0, "", "", RECORDING_UI);

            check(menu.actions.containsKey(28), "M2 pos: slot 28 camp status present");
            check(!menu.actions.containsKey(29), "M2 neg: slot 29 camp home hidden when campHomePerm=false");
            check(menu.actions.containsKey(30), "M2 pos: slot 30 camp set present when campSetPerm=true");

            // Home page tools lore includes 营地
            List<String> capturedLore = new ArrayList<>();
            CampaignMenu.UiBackend captureUi = new CampaignMenu.UiBackend() {
                @Override public Inventory createInventory(InventoryHolder h, int s, String t) { return inv(h, s); }
                @Override public void setSlot(Inventory i, int slot, Material m, String name, List<String> lore) {
                    if (name != null && name.contains("指南与工具")) capturedLore.addAll(lore);
                }
            };
            new CampaignMenu(mp.proxy, ledger, snap, Page.HOME, 0, "", "", captureUi);
            check(capturedLore.stream().anyMatch(l -> l.contains("营地")), "M2 pos: Home tools lore mentions 营地");
        }
    }

    // ---------- M3 ----------
    private static void testM3ClaimMenuRightClick(Path tmp, Path campaignTsv) throws Exception {
        try (var ledger = openLedger(tmp, campaignTsv, "m3")) {
            var toolsMenuOnly = new HandbookSnapshot.ToolsSummary(true, true, false, false, false, false, false, false, false, false, false);
            var snap = baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), toolsMenuOnly, false);
            var ctrl = controller(ledger, snap);
            var mp = new MockPlayer("QA_P3_Warp1");
            mp.perms.put("landclaim.menu", true);
            mp.perms.put("landclaim.info", false);

            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            click(ctrl, mp, 10, ClickType.RIGHT);
            check(mp.commandsRun.equals(List.of("claim menu")),
                    "M3 neg: right-click claim without landclaim.info stays on claim menu instead of erroring on claim info");

            mp.commandsRun.clear();
            mp.perms.put("landclaim.info", true);
            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            click(ctrl, mp, 10, ClickType.RIGHT);
            check(mp.commandsRun.equals(List.of("claim info")),
                    "M3 pos: right-click claim with landclaim.info runs claim info");

            // Verified LandClaimPlugin 4.0.2 node: when landclaim.menu=false and landclaim.info=true, slot 10 degrades to CLAIM_INFO
            var toolsInfoOnly = new HandbookSnapshot.ToolsSummary(true, false, true, false, false, false, false, false, false, false, false);
            var mInfoOnly = new CampaignMenu(mp.proxy, ledger, baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), toolsInfoOnly, false),
                    Page.TOOLS, 0, "", "", RECORDING_UI);
            check(mInfoOnly.actions.get(10) != null && mInfoOnly.actions.get(10).arg().equals("CLAIM_INFO"),
                    "M3 pos: when landclaim.menu denied but landclaim.info granted, slot 10 degrades cleanly to CLAIM_INFO");

            // When both landclaim.menu and landclaim.info are false, no broken claim button is rendered
            var toolsNone = new HandbookSnapshot.ToolsSummary(true, false, false, false, false, false, false, false, false, false, false);
            var mNone = new CampaignMenu(mp.proxy, ledger, baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), toolsNone, false),
                    Page.TOOLS, 0, "", "", RECORDING_UI);
            check(!mNone.actions.containsKey(10),
                    "M3 neg: when both landclaim.menu and landclaim.info denied, slot 10 omitted");
        }
    }

    // ---------- M3 real LandClaimPlugin useSeparatePremission() sync & fail-closed ----------
    private static void testM3LandClaimSeparatePermissionSync(Path tmp, Path campaignTsv) throws Exception {
        // Pure truth table matching GuiHelper.checkPermission()
        check(HandbookCollector.allowsLandClaimPermission(false, false, false),
                "M3 native pos: useSeparatePremission=false allows without node or admin");
        check(!HandbookCollector.allowsLandClaimPermission(true, false, false),
                "M3 native neg: useSeparatePremission=true denies without node or admin");
        check(HandbookCollector.allowsLandClaimPermission(true, false, true),
                "M3 native pos: useSeparatePremission=true allows with specific node");
        check(HandbookCollector.allowsLandClaimPermission(true, true, false),
                "M3 native pos: useSeparatePremission=true allows with landclaim.admin");

        try (var ledger = openLedger(tmp, campaignTsv, "m3sync")) {
            boolean[] separate = {false};
            boolean[] configBroken = {false};
            var mp = new MockPlayer("QA_P3_Warp1");
            mp.perms.put(MenuPolicy.PERM_MENU, true);
            mp.perms.put("landclaim.menu", false);
            mp.perms.put("landclaim.info", false);
            mp.perms.put("landclaim.admin", false);

            var gw = new HandbookController.Gateway() {
                private boolean lcPerm(Player p, String node) {
                    if (configBroken[0]) return false; // fail-closed
                    return HandbookCollector.allowsLandClaimPermission(separate[0], p.hasPermission("landclaim.admin"), p.hasPermission(node));
                }
                @Override public HandbookSnapshot collect(Player p, boolean forceRefresh) {
                    var tools = new HandbookSnapshot.ToolsSummary(
                            true, lcPerm(p, "landclaim.menu"), lcPerm(p, "landclaim.info"),
                            false, false, false, false, false, false, false, false);
                    return baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), tools, false);
                }
                @Override public boolean hasCommandPermission(Player p, AllowedCommand cmd) {
                    if (cmd == AllowedCommand.CLAIM_MENU || cmd == AllowedCommand.CLAIM_INFO) return lcPerm(p, cmd.permission());
                    return cmd.permission() == null || p.hasPermission(cmd.permission());
                }
                @Override public boolean campaignDonate(Player p, String goalKey, int amount) { return true; }
                @Override public boolean campaignReport(Player p, String goalKey) { return true; }
                @Override public boolean campaignClaim(Player p, String receiptId) { return true; }
                @Override public boolean campaignAdvance(Player p) { return true; }
                @Override public void campaignHistoryText(Player p, int eraZeroBased) {}
                @Override public void activityDonate(Player p, String cycleKey, String goalId, int amount) {}
                @Override public void activityReport(Player p, String cycleKey, String goalId) {}
                @Override public void activityClaim(Player p, String cycleKey) {}
                @Override public boolean openOwnedTechBook(Player p) { return false; }
                @Override public boolean isQuestsEnabled() { return true; }
                @Override public Optional<String> lookupLoadedQuestName(String questId) { return Optional.empty(); }
                @Override public void scheduleNextTick(Runnable task) { task.run(); }
            };
            var ctrl = new HandbookController(ledger, Logger.getLogger("P3SecTest"), gw, RECORDING_UI, () -> 10_000L);

            // 1) useSeparatePremission=false: both CLAIM_MENU (left) and CLAIM_INFO (right) work with zero extra messages
            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            check(mp.menu().actions.get(10) != null && mp.menu().actions.get(10).arg().equals("CLAIM_MENU"),
                    "M3 sync pos: separate=false renders CLAIM_MENU even when node=false");
            click(ctrl, mp, 10, ClickType.LEFT);
            check(mp.commandsRun.equals(List.of("claim menu")) && mp.messages.isEmpty(),
                    "M3 sync pos: separate=false left-click runs claim menu with zero extra messages");
            mp.commandsRun.clear();
            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            click(ctrl, mp, 10, ClickType.RIGHT);
            check(mp.commandsRun.equals(List.of("claim info")) && mp.messages.isEmpty(),
                    "M3 sync pos: separate=false right-click runs claim info with zero extra messages");

            // 2) useSeparatePremission=true, only landclaim.info=true -> degrades to CLAIM_INFO
            separate[0] = true;
            mp.perms.put("landclaim.info", true);
            mp.commandsRun.clear();
            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            check(mp.menu().actions.get(10) != null && mp.menu().actions.get(10).arg().equals("CLAIM_INFO"),
                    "M3 sync pos: separate=true & info-only renders CLAIM_INFO");
            click(ctrl, mp, 10, ClickType.LEFT);
            check(mp.commandsRun.equals(List.of("claim info")),
                    "M3 sync pos: separate=true & info-only left-click runs claim info");

            // 3) useSeparatePremission=true, landclaim.admin=true -> allows CLAIM_MENU even without landclaim.menu
            mp.perms.put("landclaim.info", false);
            mp.perms.put("landclaim.admin", true);
            mp.commandsRun.clear();
            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            click(ctrl, mp, 10, ClickType.LEFT);
            check(mp.commandsRun.equals(List.of("claim menu")),
                    "M3 sync pos: separate=true & landclaim.admin allows claim menu");

            // 4) Fail-closed if LandClaimPlugin config becomes unavailable between open and click
            mp.commandsRun.clear();
            mp.messages.clear();
            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            configBroken[0] = true;
            click(ctrl, mp, 10, ClickType.LEFT);
            check(mp.commandsRun.isEmpty() && mp.menu() == null,
                    "M3 sync neg: config error fail-closed blocks execution and closes menu");
        }
    }

    // ---------- M4 ----------
    private static void testM4NextStoryPermission(Path tmp, Path campaignTsv) throws Exception {
        try (var ledger = openLedger(tmp, campaignTsv, "m4")) {
            var next = new HandbookSnapshot.QuestCard("vol01", "01-失联第一夜", "推荐接取", "报到", false, false);
            var qNoTake = new HandbookSnapshot.QuestsSummary(true, false, false, false, false, false, next, "报到", List.of(), List.of(),
                    false, true, true, true);
            var mp = new MockPlayer("QA_P3_Warp1");
            var m1 = new CampaignMenu(mp.proxy, ledger, baseSnap(qNoTake, new HandbookSnapshot.ToolsSummary(false, false, false, false), false),
                    Page.TASKS, 0, "", "", RECORDING_UI);
            check(!m1.actions.containsKey(10), "M4 neg: nextStory slot 10 has no action when quests.take denied");

            var qCanTake = new HandbookSnapshot.QuestsSummary(true, false, false, false, false, false, next, "报到", List.of(), List.of(),
                    true, true, true, true);
            var m2 = new CampaignMenu(mp.proxy, ledger, baseSnap(qCanTake, new HandbookSnapshot.ToolsSummary(false, false, false, false), false),
                    Page.TASKS, 0, "", "", RECORDING_UI);
            check(m2.actions.containsKey(10), "M4 pos: nextStory slot 10 active when quests.take granted");
        }
    }

    // ---------- M5 ----------
    private static void testM5FeedbackAvailability(Path tmp, Path campaignTsv) throws Exception {
        try (var ledger = openLedger(tmp, campaignTsv, "m5")) {
            var mp = new MockPlayer("QA_P3_Warp1");
            var noFb = new HandbookSnapshot.ToolsSummary(false, false, false, false, false, false, false, false, false, false);
            var homeNoFb = new CampaignMenu(mp.proxy, ledger, baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), noFb, false),
                    Page.HOME, 0, "", "", RECORDING_UI);
            var noticesNoFb = new CampaignMenu(mp.proxy, ledger, baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), noFb, false),
                    Page.NOTICES, 0, "", "", RECORDING_UI);
            check(!homeNoFb.actions.containsKey(50), "M5 neg: Home hides feedback slot 50 when feedbackAvailable=false");
            check(!noticesNoFb.actions.containsKey(32), "M5 neg: Notices hides feedback slot 32 when feedbackAvailable=false");

            var yesFb = new HandbookSnapshot.ToolsSummary(false, false, false, false, false, true, false, false, false, false);
            var homeYesFb = new CampaignMenu(mp.proxy, ledger, baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), yesFb, false),
                    Page.HOME, 0, "", "", RECORDING_UI);
            check(homeYesFb.actions.containsKey(50), "M5 pos: Home shows feedback slot 50 when feedbackAvailable=true");
        }
    }

    // ---------- M6 ----------
    private static void testM6TpaAcceptDenyButtons(Path tmp, Path campaignTsv) throws Exception {
        try (var ledger = openLedger(tmp, campaignTsv, "m6")) {
            var tools = new HandbookSnapshot.ToolsSummary(false, false, true, false, true, false, false, false, false, false);
            var snap = baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), tools, false);
            var ctrl = controller(ledger, snap);
            var mp = new MockPlayer("QA_P3_Warp1");
            mp.perms.put("tphandler.tpa", true);
            mp.perms.put("tphandler.tpaccept", false);
            mp.perms.put("tphandler.tpdeny", true);

            ctrl.openMenu(mp.proxy, Page.TOOLS, 0, "", "", false);
            click(ctrl, mp, 10, ClickType.LEFT);
            String joined = String.join("\n", mp.messages);
            check(joined.contains("[发起 /tpa ]"), "M6 pos: /tpa button shown");
            check(!joined.contains("[接受]"), "M6 neg: /tpaccept button hidden when permission denied");
            check(joined.contains("[拒绝]"), "M6 pos: /tpdeny button shown when permission granted");
        }
    }

    // ---------- M7 ----------
    private static void testM7RewardsAndActivitiesAvailability(Path tmp, Path campaignTsv) throws Exception {
        try (var ledger = openLedger(tmp, campaignTsv, "m7")) {
            var mp = new MockPlayer("QA_P3_Warp1");
            var noRewards = new HandbookSnapshot.ToolsSummary(false, false, false, false, false, false, false, false, false, false);
            var claimMenu = new CampaignMenu(mp.proxy, ledger, baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), noRewards, false),
                    Page.CLAIM, 0, "", "", RECORDING_UI);
            check(!claimMenu.actions.containsKey(47), "M7 neg: Claim hides WQ_REWARDS slot 47 when p2aRewardsAvailable=false");

            var actMenu = new CampaignMenu(mp.proxy, ledger, baseSnap(HandbookSnapshot.QuestsSummary.unavailable(), noRewards, false),
                    Page.ACTIVITIES, 0, "", "", RECORDING_UI);
            check(!actMenu.actions.containsKey(28), "M7 neg: Activities empty state does not bind WQ_ACTIVITIES when expansionAvailable=false");
        }
    }

    // ---------- NonOpCommandTreeFilter ----------
    private static void testNonOpCommandTreeFilter() {
        List<String> base = List.of(
                "menu", "handbook", "wastelandprogression:menu", "wastelandprogression:wq", "wq", "worldquest",
                "claim", "unclaim", "landclaimplugin:claim", "landclaimplugin:unclaim",
                "tpa", "tpaccept", "tpdeny", "tpcancel", "tphandler:tpa",
                "home", "sethome", "camp", "delhome", "deathchest", "tphandler", "tph",
                "help", "minecraft:help",
                "customplugin:unique_only" // NO plain "unique_only" exists!
        );

        // Non-OP normal player (canUseMenu=true, TPHandler home disabled, DeathChest absent)
        List<String> nonOp = new ArrayList<>(base);
        NonOpCommandTreeFilter.filterCommands(nonOp, false, true, true, true, true, true,
                Map.of("handbook", "menu", "worldquest", "wq"), Set.of("handbook","worldquest","wastelandprogression:menu","wastelandprogression:wq","landclaimplugin:claim","landclaimplugin:unclaim","tphandler:tpa","minecraft:help"));
        check(!nonOp.contains("wastelandprogression:menu"), "filter hides redundant wastelandprogression:menu");
        check(!nonOp.contains("landclaimplugin:claim"), "filter hides redundant landclaimplugin:claim");
        check(!nonOp.contains("minecraft:help"), "filter hides redundant minecraft:help");
        check(nonOp.contains("customplugin:unique_only"), "filter PRESERVES unique namespaced command with no short form");
        check(!nonOp.contains("handbook") && !nonOp.contains("worldquest"), "filter hides duplicate own aliases");
        check(!nonOp.contains("delhome") && !nonOp.contains("deathchest") && !nonOp.contains("tphandler") && !nonOp.contains("tph"),
                "filter hides confirmed disabled TPHandler roots");
        check(nonOp.containsAll(List.of("menu", "wq", "claim", "unclaim", "tpa", "tpaccept", "tpdeny", "tpcancel", "home", "sethome", "camp", "help")),
                "filter preserves all useful player roots including LandClaim/TPA/Camp/vanilla help");

        // Non-OP without wasteland.menu
        List<String> noMenu = new ArrayList<>(base);
        NonOpCommandTreeFilter.filterCommands(noMenu, false, false, true, true, true, true,
                Map.of("handbook", "menu", "worldquest", "wq"), Set.of("handbook","worldquest","wastelandprogression:menu","wastelandprogression:wq","landclaimplugin:claim","landclaimplugin:unclaim","tphandler:tpa","minecraft:help"));
        check(!noMenu.contains("menu") && !noMenu.contains("handbook"), "filter hides menu/handbook when wasteland.menu denied");

        // OP player -> completely untouched
        List<String> opList = new ArrayList<>(base);
        NonOpCommandTreeFilter.filterCommands(opList, true, false, true, true, true, true,
                Map.of("handbook", "menu", "worldquest", "wq"), Set.of("handbook","worldquest","wastelandprogression:menu","wastelandprogression:wq","landclaimplugin:claim","landclaimplugin:unclaim","tphandler:tpa","minecraft:help"));
        check(opList.equals(base), "filter leaves OP command tree 100% untouched");
    }

    // ---------- Tab completion fixes ----------
    private static void testWqTabCompletionFixes() {
        var noMenuTabs = WastelandProgression.completeWqFirstArg(false, false, false, false, false, false, "");
        check(!noMenuTabs.contains("menu"), "tab hides menu when wasteland.menu denied");
        check(!noMenuTabs.contains("rewards") && !noMenuTabs.contains("regions") && !noMenuTabs.contains("activities"),
                "tab hides disabled subsystems");
        check(!noMenuTabs.contains("setup") && !noMenuTabs.contains("pause"), "tab hides console admin ops from players");

        var caseInsensitive = WastelandProgression.completeWqFirstArg(false, true, true, true, true, true, "ST");
        check(caseInsensitive.equals(List.of("status")), "tab first arg is case-insensitive");

        var titles = WastelandProgression.completeWqSimpleArg("titles", "n", List.of());
        check(titles.equals(List.of("none")), "tab titles includes none and filters by prefix");

        var claims = WastelandProgression.completeWqSimpleArg("claim", "c", List.of("c1", "e1", "c2"));
        check(claims.equals(List.of("c1", "c2")), "tab claim filters by prefix");
    }
}
