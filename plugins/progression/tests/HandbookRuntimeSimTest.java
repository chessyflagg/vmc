package io.wasteland.progression;

import io.wasteland.progression.MenuPolicy.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * Runtime simulation tests using standard Java dynamic proxies against Paper 26.4.1 API.
 * Exercises real CampaignMenu + HandbookController + CampaignLedger + NoticeFeed +
 * InventoryClickEvent + InventoryDragEvent across the full P0-B test matrix without starting a server.
 */
public final class HandbookRuntimeSimTest {
    public static final class SimBuildInfo implements io.papermc.paper.ServerBuildInfo {
        @Override public net.kyori.adventure.key.Key brandId() { return BRAND_PAPER_ID; }
        @Override public boolean isBrandCompatible(net.kyori.adventure.key.Key k) { return true; }
        @Override public String brandName() { return "PaperSim"; }
        @Override public String minecraftVersionId() { return "26.4.1"; }
        @Override public String minecraftVersionName() { return "26.4.1"; }
        @Override public OptionalInt buildNumber() { return OptionalInt.of(81); }
        @Override public java.time.Instant buildTime() { return java.time.Instant.EPOCH; }
        @Override public Optional<String> gitBranch() { return Optional.of("main"); }
        @Override public Optional<String> gitCommit() { return Optional.of("28342c2"); }
        @Override public String asString(StringRepresentation rep) { return "PaperSim-26.4.1"; }
    }
    private static int passed = 0;
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    private static final class MockPlayerState {
        final UUID id = UUID.randomUUID();
        final String name;
        boolean online = true;
        boolean op;
        int firstEmpty = 0;
        final Map<String, Boolean> perms = new HashMap<>();
        final List<String> messages = new ArrayList<>();
        final List<String> commandsRun = new ArrayList<>();
        boolean throwOnCommand;
        Inventory openTop;
        InventoryView openView;
        Player proxy;
        final PlayerInventory invProxy;

        MockPlayerState(String name, boolean op) {
            this.name = name;
            this.op = op;
            this.invProxy = (PlayerInventory) Proxy.newProxyInstance(
                    PlayerInventory.class.getClassLoader(),
                    new Class<?>[]{PlayerInventory.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "firstEmpty" -> firstEmpty;
                        case "getSize" -> 36;
                        case "getContents", "getStorageContents" -> new ItemStack[36];
                        case "getHolder" -> this.proxy;
                        case "getType" -> InventoryType.PLAYER;
                        default -> defaultReturn(m.getReturnType());
                    });
            this.proxy = (Player) Proxy.newProxyInstance(
                    Player.class.getClassLoader(),
                    new Class<?>[]{Player.class},
                    (p, m, a) -> {
                        switch (m.getName()) {
                            case "getUniqueId": return id;
                            case "getName": return name;
                            case "isOnline": return online;
                            case "isOp": return op;
                            case "hasPermission":
                                String perm = String.valueOf(a[0]);
                                if (perms.containsKey(perm)) return perms.get(perm);
                                return op || perm.equals(MenuPolicy.PERM_MENU)
                                        || perm.equals(MenuPolicy.PERM_SF_GUIDE)
                                        || perm.equals(MenuPolicy.PERM_SF_SEARCH)
                                        || perm.equals("quests.take") || perm.equals("quests.list")
                                        || perm.equals("quests.stats") || perm.equals("quests.quest")
                                        || perm.equals("airdrop.user") || perm.equals("tphandler.tpa")
                                        || perm.equals("landclaim.info");
                            case "sendMessage":
                                if (a != null && a.length > 0 && a[0] != null) {
                                    if (a[0] instanceof Component c) messages.add(PLAIN.serialize(c));
                                    else messages.add(String.valueOf(a[0]));
                                }
                                return null;
                            case "performCommand":
                                String cmd = String.valueOf(a[0]);
                                if (throwOnCommand) throw new RuntimeException("simulated external plugin crash");
                                commandsRun.add(cmd);
                                return true;
                            case "getInventory": return invProxy;
                            case "openInventory":
                                if (a != null && a.length == 1 && a[0] instanceof Inventory inv) {
                                    openTop = inv;
                                    openView = createView(this.proxy, inv, invProxy);
                                    return openView;
                                }
                                return openView;
                            case "getOpenInventory":
                                if (openView == null) {
                                    Inventory empty = createMockInventory(null, 9, "空");
                                    openTop = empty;
                                    openView = createView(this.proxy, empty, invProxy);
                                }
                                return openView;
                            case "closeInventory":
                                Inventory empty = createMockInventory(null, 9, "空");
                                openTop = empty;
                                openView = createView(this.proxy, empty, invProxy);
                                return null;
                            case "equals": return p == a[0];
                            case "hashCode": return System.identityHashCode(p);
                            case "toString": return "MockPlayer(" + name + ")";
                            default: return defaultReturn(m.getReturnType());
                        }
                    });
        }

        CampaignMenu currentMenu() {
            return openTop != null && openTop.getHolder() instanceof CampaignMenu cm ? cm : null;
        }
    }

    private static Object defaultReturn(Class<?> rt) {
        if (rt == boolean.class) return false;
        if (rt == int.class) return 0;
        if (rt == long.class) return 0L;
        if (rt == double.class) return 0.0;
        if (rt == float.class) return 0f;
        return null;
    }

    private static Inventory createMockInventory(InventoryHolder holder, int size, String title) {
        ItemStack[] contents = new ItemStack[size];
        return (Inventory) Proxy.newProxyInstance(
                Inventory.class.getClassLoader(),
                new Class<?>[]{Inventory.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getHolder" -> holder;
                    case "getSize" -> size;
                    case "getType" -> InventoryType.CHEST;
                    case "getItem" -> { int i = (Integer) a[0]; yield (i >= 0 && i < size) ? contents[i] : null; }
                    case "setItem" -> { int i = (Integer) a[0]; if (i >= 0 && i < size) contents[i] = (ItemStack) a[1]; yield null; }
                    case "getContents" -> contents.clone();
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "MockInventory(" + title + "," + size + ")";
                    default -> defaultReturn(m.getReturnType());
                });
    }

    private static InventoryView createView(Player player, Inventory top, Inventory bottom) {
        return (InventoryView) Proxy.newProxyInstance(
                InventoryView.class.getClassLoader(),
                new Class<?>[]{InventoryView.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getTopInventory" -> top;
                    case "getBottomInventory" -> bottom;
                    case "getPlayer" -> player;
                    case "getType" -> InventoryType.CHEST;
                    case "getInventory" -> {
                        int raw = (Integer) a[0];
                        yield raw < 0 ? null : (raw < top.getSize() ? top : bottom);
                    }
                    case "convertSlot" -> {
                        int raw = (Integer) a[0];
                        yield raw < top.getSize() ? raw : raw - top.getSize();
                    }
                    case "getSlotType" -> InventoryType.SlotType.CONTAINER;
                    case "getItem" -> {
                        int raw = (Integer) a[0];
                        yield (raw >= 0 && raw < top.getSize()) ? top.getItem(raw) : null;
                    }
                    case "getCursor" -> null;
                    default -> defaultReturn(m.getReturnType());
                });
    }

    private static ItemMeta createMockItemMeta() {
        final Component[] display = {null};
        final List<Component>[] lore = new List[]{List.of()};
        return (ItemMeta) Proxy.newProxyInstance(
                ItemMeta.class.getClassLoader(),
                new Class<?>[]{ItemMeta.class},
                (p, m, a) -> switch (m.getName()) {
                    case "displayName" -> {
                        if (a != null && a.length == 1) { display[0] = (Component) a[0]; yield null; }
                        yield display[0];
                    }
                    case "lore" -> {
                        if (a != null && a.length == 1) { lore[0] = (List<Component>) a[0]; yield null; }
                        yield lore[0];
                    }
                    case "setDisplayName" -> { display[0] = a[0] == null ? null : Component.text(String.valueOf(a[0])); yield null; }
                    case "setLore" -> { yield null; }
                    case "hasDisplayName" -> display[0] != null;
                    case "hasLore" -> lore[0] != null && !lore[0].isEmpty();
                    case "clone" -> createMockItemMeta();
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    default -> defaultReturn(m.getReturnType());
                });
    }

    private static void initMockBukkitServer() {
        ItemFactory itemFactory = (ItemFactory) Proxy.newProxyInstance(
                ItemFactory.class.getClassLoader(),
                new Class<?>[]{ItemFactory.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getItemMeta", "asMetaFor" -> createMockItemMeta();
                    case "isApplicable" -> true;
                    case "equals" -> a[0] == a[1];
                    default -> defaultReturn(m.getReturnType());
                });
        Logger logger = Logger.getLogger("HandbookRuntimeSimTest");
        Server server = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(),
                new Class<?>[]{Server.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getName" -> "PaperSim";
                    case "getVersion", "getBukkitVersion" -> "26.4.1-sim";
                    case "getLogger" -> logger;
                    case "getItemFactory" -> itemFactory;
                    case "createInventory" -> {
                        InventoryHolder holder = (InventoryHolder) a[0];
                        int size = (a[1] instanceof Integer i) ? i : 27;
                        String title = a.length >= 3 ? String.valueOf(a[2]) : "";
                        yield createMockInventory(holder, size, title);
                    }
                    default -> defaultReturn(m.getReturnType());
                });
        if (Bukkit.getServer() == null) {
            Bukkit.setServer(server);
        }
    }

    private static void runQueue(Queue<Runnable> tasks) {
        int guard = 0;
        while (!tasks.isEmpty() && guard++ < 50) {
            tasks.poll().run();
        }
    }

    private static InventoryClickEvent click(MockPlayerState actor, InventoryView view, int rawSlot, ClickType type) {
        return new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, rawSlot, type, InventoryAction.PICKUP_ALL);
    }

    public static void main(String[] args) throws Exception {
        initMockBukkitServer();
        Path tmp = Path.of(args[0]);
        Files.createDirectories(tmp);
        CampaignPlan plan = CampaignPlan.read(Files.newInputStream(Path.of(args[1])));

        Path statusFile = tmp.resolve("status.json");
        Path changelogFile = tmp.resolve("changelog.json");
        long[] nowSec = {1_800_000_000L};
        long[] clockMs = {1_800_000_000_000L};
        Files.writeString(statusFile, """
                {"checked_at":1799999990,"state":"online","announcement":{"id":"ann-1","title":"手册测试","message":"欢迎使用幸存者手册","published_at":1799999000,"expires_at":1800001000,"url":"/guide/changelog.html"}}
                """);
        Files.writeString(changelogFile, """
                [{"date":"2026-12-25","title":"幸存者手册","changes":["新增 /menu 统一入口"]}]
                """);
        NoticeFeed notices = new NoticeFeed(statusFile, changelogFile, () -> nowSec[0]);

        try (CampaignLedger ledger = new CampaignLedger(tmp.resolve("sim-campaign.properties"), plan)) {
            Queue<Runnable> scheduler = new ArrayDeque<>();
            AtomicBoolean problemCalled = new AtomicBoolean(false);
            AtomicInteger ownedBookOpened = new AtomicInteger(0);
            AtomicInteger refreshCount = new AtomicInteger(0);
            AtomicInteger campaignDonates = new AtomicInteger(0);
            AtomicInteger activityDonates = new AtomicInteger(0);
            AtomicInteger activityClaims = new AtomicInteger(0);

            // Mutable scenario flags for testing normal / OP / missing plugin / newcomer / JEG / sfzh
            boolean[] newcomerMode = {false};
            boolean[] hasOwnedBook = {false};
            boolean[] slimefunEnabled = {true};
            boolean[] jegPresent = {true};
            boolean[] jegCompatible = {true};
            boolean[] ownedBookOpenSucceeds = {true};
            boolean[] sfzhAvailable = {false};
            boolean[] airdropEnabled = {true};
            boolean[] landClaimEnabled = {true};
            boolean[] tpaEnabled = {true};
            boolean[] expansionEnabled = {true};
            boolean[] noticesEnabled = {true};
            boolean[] questsEnabled = {true};

            var sampleGoal = new Expansion.GoalView("iron", "donate", "交付 铁锭", "IRON_INGOT", 4, 16, false);
            var sampleAct = new Expansion.ActivityView("week-2026-12-21", "营地修缮", "weekly",
                    System.currentTimeMillis() - 3600_000L, System.currentTimeMillis() + 86400_000L, 0,
                    "BREAD", "面包", 6, false, true, false, false, "NONE", List.of(sampleGoal));
            var claimableAct = new Expansion.ActivityView("exp-relay-2026-12-21", "信号站巡检", "expedition",
                    System.currentTimeMillis() - 7200_000L, System.currentTimeMillis() + 86400_000L, 0,
                    "IRON_INGOT", "铁锭", 4, true, false, true, true, "NONE", List.of());

            HandbookController.Gateway gateway = new HandbookController.Gateway() {
                @Override
                public HandbookSnapshot collect(Player p, boolean forceRefresh) {
                    if (forceRefresh) refreshCount.incrementAndGet();
                    var camp = new HandbookSnapshot.CampaignSummary(
                            ledger.era(), ledger.difficulty(), true, false, false, "NONE",
                            0, 16, false, !newcomerMode[0], "", ledger.available(p.getUniqueId().toString()));
                    var qSum = questsEnabled[0]
                            ? new HandbookSnapshot.QuestsSummary(
                                    true, !newcomerMode[0], !newcomerMode[0], true, true, true,
                                    new HandbookSnapshot.QuestCard("vol01", "01-失联第一夜", "推荐接取", "前往联络员报到", false, false),
                                    "前往联络员报到",
                                    List.of(new HandbookSnapshot.QuestCard("vol02", "02-建立据点", "进行中（阶段 1/2）", "点击查看", true, false)),
                                    List.of(new HandbookSnapshot.QuestCard("daily_5_wood", "木料征集", "可接取", "点击接取", false, false)),
                                    p.hasPermission("quests.take"), p.hasPermission("quests.list"),
                                    p.hasPermission("quests.stats"), p.hasPermission("quests.quest"))
                            : HandbookSnapshot.QuestsSummary.unavailable();
                    var tech = slimefunEnabled[0]
                            ? new HandbookSnapshot.TechSummary(true, true, jegPresent[0], jegCompatible[0],
                                    p.hasPermission(MenuPolicy.PERM_SF_OPEN_GUIDE), hasOwnedBook[0],
                                    p.hasPermission(MenuPolicy.PERM_SF_GUIDE), p.hasPermission(MenuPolicy.PERM_SF_SEARCH),
                                    sfzhAvailable[0])
                            : HandbookSnapshot.TechSummary.unavailable();
                    var intel = new HandbookSnapshot.IntelSummary(
                            true, false, false, false, -1, false, 0,
                            airdropEnabled[0], p.hasPermission("airdrop.user"), 0, "", 600,
                            landClaimEnabled[0] ? "荒野（未认领）" : "");
                    var tools = new HandbookSnapshot.ToolsSummary(
                            landClaimEnabled[0], landClaimEnabled[0] && p.hasPermission("landclaim.info"),
                            tpaEnabled[0] && p.hasPermission("tphandler.tpa"), true);
                    List<Expansion.ActivityView> acts = expansionEnabled[0] ? List.of(sampleAct, claimableAct) : List.of();
                    List<Expansion.ActivityView> claimActs = expansionEnabled[0] ? List.of(claimableAct) : List.of();
                    return new HandbookSnapshot(camp, qSum, tech, intel,
                            noticesEnabled[0] ? notices.snapshot(forceRefresh) : null,
                            expansionEnabled[0], acts, claimActs, tools);
                }
                @Override public boolean campaignDonate(Player p, String goalKey, int amount) { campaignDonates.incrementAndGet(); return true; }
                @Override public boolean campaignReport(Player p, String goalKey) { return true; }
                @Override public boolean campaignClaim(Player p, String receiptId) { return true; }
                @Override public boolean campaignAdvance(Player p) { return true; }
                @Override public void campaignHistoryText(Player p, int eraZeroBased) {}
                @Override public void activityDonate(Player p, String cycleKey, String goalId, int amount) { activityDonates.incrementAndGet(); }
                @Override public void activityReport(Player p, String cycleKey, String goalId) {}
                @Override public void activityClaim(Player p, String cycleKey) { activityClaims.incrementAndGet(); }
                @Override public boolean openOwnedTechBook(Player p) { ownedBookOpened.incrementAndGet(); return ownedBookOpenSucceeds[0]; }
                @Override public boolean isQuestsEnabled() { return questsEnabled[0]; }
                @Override public Optional<String> lookupLoadedQuestName(String questId) {
                    if ("vol01".equals(questId)) return Optional.of("01-失联第一夜");
                    if ("daily_5_wood".equals(questId)) return Optional.of("木料征集");
                    return Optional.empty();
                }
                @Override public boolean showQuestObjectives(Player p,String questId) {
                    if (!"vol02".equals(questId)) return false;
                    p.sendMessage("SELECTED_OBJECTIVES_VOL02");
                    return true;
                }
                @Override public void scheduleNextTick(Runnable task) { scheduler.add(task); }
            };

            record RenderedSlot(Material material, String name, List<String> lore) {}
            Map<Inventory, Map<Integer, RenderedSlot>> renderedByInv = new IdentityHashMap<>();
            CampaignMenu.UiBackend simUi = new CampaignMenu.UiBackend() {
                @Override
                public Inventory createInventory(InventoryHolder holder, int size, String title) {
                    Inventory inv = createMockInventory(holder, size, title);
                    renderedByInv.put(inv, new HashMap<>());
                    return inv;
                }
                @Override
                public void setSlot(Inventory inv, int slot, Material mat, String name, List<String> lore) {
                    renderedByInv.computeIfAbsent(inv, k -> new HashMap<>()).put(slot, new RenderedSlot(mat, name, lore));
                }
            };
            HandbookController controller = new HandbookController(ledger, Logger.getLogger("Sim"), gateway, simUi, () -> clockMs[0]);

            // === 1. Permission Denied & Console Sender ===
            MockPlayerState denied = new MockPlayerState("NoPermUser", false);
            denied.perms.put(MenuPolicy.PERM_MENU, false);
            controller.handleMenuCommand(denied.proxy, new String[0]);
            check(denied.currentMenu() == null, "denied player cannot open /menu");
            check(denied.messages.stream().anyMatch(s -> s.contains("没有权限")), "denied player gets permission message");
            check(controller.tabCompleteMenu(denied.proxy, new String[]{""}).isEmpty(), "denied player gets empty tab completion");

            List<String> consoleMsgs = new ArrayList<>();
            ConsoleCommandSender console = (ConsoleCommandSender) Proxy.newProxyInstance(
                    ConsoleCommandSender.class.getClassLoader(),
                    new Class<?>[]{ConsoleCommandSender.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "hasPermission" -> true;
                        case "sendMessage" -> { consoleMsgs.add(String.valueOf(a[0])); yield null; }
                        default -> defaultReturn(m.getReturnType());
                    });
            controller.handleMenuCommand(console, new String[0]);
            check(consoleMsgs.stream().anyMatch(s -> s.contains("控制台")), "console /menu prints safe console guidance");

            // === 2. Normal Player (Newcomer vs Veteran) & Tech Guide Permission Rules ===
            MockPlayerState normal = new MockPlayerState("SurvivorA", false);
            newcomerMode[0] = true;
            controller.handleMenuCommand(normal.proxy, new String[0]);
            CampaignMenu homeNew = normal.currentMenu();
            check(homeNew != null && homeNew.page == Page.HOME && homeNew.inventory.getSize() == 54, "normal newcomer opens 54-slot HOME");
            check(homeNew.actions.get(10).kind() == ActionKind.OPEN_PAGE && homeNew.actions.get(10).arg().equals("TASKS"), "newcomer slot 10 = TASKS");
            check(homeNew.actions.get(16).kind() == ActionKind.OPEN_PAGE && homeNew.actions.get(16).arg().equals("TOOLS"), "newcomer slot 16 = TOOLS");
            check(homeNew.actions.get(45).kind() == ActionKind.CLOSE, "HOME slot 45 = CLOSE (no redundant back)");

            // Normal player without book clicks TECH_GUIDE -> must execute /sf guide (NO bookless bypass!)
            hasOwnedBook[0] = false;
            InventoryClickEvent techNoBook = click(normal, normal.openView, 14, ClickType.LEFT);
            controller.onInventoryClick(techNoBook);
            check(techNoBook.isCancelled(), "tech click event cancelled");
            runQueue(scheduler);
            check(normal.commandsRun.equals(List.of("sf guide")), "normal player without book runs /sf guide (no open_guide bypass)");
            check(ownedBookOpened.get() == 0, "owned book opener NOT called when player has no book");

            // Normal player WITH owned book clicks TECH_GUIDE -> opens natively without duplicate /sf guide!
            normal.commandsRun.clear();
            hasOwnedBook[0] = true;
            controller.handleMenuCommand(normal.proxy, new String[0]);
            controller.onInventoryClick(click(normal, normal.openView, 14, ClickType.LEFT));
            runQueue(scheduler);
            check(ownedBookOpened.get() == 1 && normal.commandsRun.isEmpty(), "normal player with book opens natively without duplicating book");

            // Normal player lacking both open_guide and guide perms -> fallback hint, zero command executed
            normal.commandsRun.clear();
            normal.messages.clear();
            hasOwnedBook[0] = false;
            normal.perms.put(MenuPolicy.PERM_SF_GUIDE, false);
            controller.handleMenuCommand(normal.proxy, new String[0]);
            controller.onInventoryClick(click(normal, normal.openView, 14, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.commandsRun.isEmpty() && normal.messages.stream().anyMatch(s -> s.contains("科技工坊")),
                    "restricted player gets tech fallback hint without bypassing");
            normal.perms.remove(MenuPolicy.PERM_SF_GUIDE);

            // === 3. OP Player: uses /sf open_guide (SURVIVAL_MODE, never cheat) ===
            MockPlayerState op = new MockPlayerState("AdminOp", true);
            newcomerMode[0] = false;
            controller.handleMenuCommand(op.proxy, new String[0]);
            controller.onInventoryClick(click(op, op.openView, 14, ClickType.LEFT));
            runQueue(scheduler);
            check(op.commandsRun.equals(List.of("sf open_guide")), "OP uses whitelisted sf open_guide (SURVIVAL_MODE)");

            // === 4. Anti-Theft Click / Drag / Hotkey / Shift / Offhand / Bottom / Non-Owner / Busy-Lock ===
            controller.handleMenuCommand(normal.proxy, new String[0]);
            CampaignMenu guardMenu = normal.currentMenu();
            for (ClickType dangerous : List.of(ClickType.SHIFT_LEFT, ClickType.SHIFT_RIGHT, ClickType.NUMBER_KEY,
                    ClickType.SWAP_OFFHAND, ClickType.DOUBLE_CLICK, ClickType.DROP, ClickType.CONTROL_DROP, ClickType.MIDDLE)) {
                InventoryClickEvent ev = click(normal, normal.openView, 10, dangerous);
                controller.onInventoryClick(ev);
                check(ev.isCancelled() && scheduler.isEmpty(), "dangerous click " + dangerous + " cancelled with zero execution");
            }
            InventoryClickEvent bottomClick = click(normal, normal.openView, 54, ClickType.LEFT);
            controller.onInventoryClick(bottomClick);
            check(bottomClick.isCancelled() && scheduler.isEmpty(), "bottom inventory click cancelled");

            InventoryClickEvent outsideClick = click(normal, normal.openView, -999, ClickType.LEFT);
            controller.onInventoryClick(outsideClick);
            check(outsideClick.isCancelled() && scheduler.isEmpty(), "outside click cancelled");

            // Non-owner clicking someone else's menu
            InventoryClickEvent wrongOwner = click(op, createView(op.proxy, guardMenu.inventory, op.invProxy), 10, ClickType.LEFT);
            controller.onInventoryClick(wrongOwner);
            check(wrongOwner.isCancelled() && scheduler.isEmpty(), "non-owner click cancelled");

            // InventoryDragEvent on menu cancelled (using null cursor/empty map so no CraftItemStack registry needed)
            InventoryDragEvent dragOnMenu = new InventoryDragEvent(normal.openView, null, null, false, Map.of());
            controller.onInventoryDrag(dragOnMenu);
            check(dragOnMenu.isCancelled(), "drag on menu cancelled");

            // Verify zero P1 region strings rendered on home screen
            var homeRendered = renderedByInv.get(guardMenu.inventory);
            check(homeRendered != null && homeRendered.values().stream().noneMatch(r -> r.name().contains("区域") || r.lore().stream().anyMatch(l -> l.contains("区域修复"))),
                    "no P1 region entry rendered on home menu");

            // Non-menu normal chest NOT touched by click or drag handlers
            Inventory plainChest = createMockInventory(null, 27, "普通箱子");
            InventoryView plainView = createView(normal.proxy, plainChest, normal.invProxy);
            InventoryClickEvent plainClick = click(normal, plainView, 5, ClickType.LEFT);
            controller.onInventoryClick(plainClick);
            check(!plainClick.isCancelled(), "normal chest click NOT cancelled");
            InventoryDragEvent plainDrag = new InventoryDragEvent(plainView, null, null, false, Map.of());
            controller.onInventoryDrag(plainDrag);
            check(!plainDrag.isCancelled(), "normal chest drag NOT cancelled");

            // Busy lock + reopen safety: clicking slot 12 queues 1 task; second click while busy ignored;
            // reopening /menu invalidates old holder so stale queued task does NOT fire!
            controller.onInventoryClick(click(normal, normal.openView, 12, ClickType.LEFT));
            check(guardMenu.busy && scheduler.size() == 1, "first click sets busy and queues task");
            controller.onInventoryClick(click(normal, normal.openView, 12, ClickType.LEFT));
            check(scheduler.size() == 1, "second rapid click blocked by busy lock");
            controller.handleMenuCommand(normal.proxy, new String[]{"tools"});
            check(normal.currentMenu().page == Page.TOOLS, "reopening /menu tools while open succeeds cleanly");
            runQueue(scheduler);
            check(normal.currentMenu().page == Page.TOOLS, "stale task from prior menu holder aborted safely");

            // === 5. Multi-Page Navigation, Back Stack, Refresh, Close & Legacy /wq Routing ===
            controller.handleMenuCommand(normal.proxy, new String[0]);
            // HOME -> WORLD -> CHAPTER 1 -> DONATE -> BACK (WORLD) -> BACK (HOME)
            controller.onInventoryClick(click(normal, normal.openView, 12, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu().page == Page.WORLD, "HOME -> WORLD");

            controller.onInventoryClick(click(normal, normal.openView, 10, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu().page == Page.CHAPTER && normal.currentMenu().chapter == 1, "WORLD -> CHAPTER 1");

            controller.onInventoryClick(click(normal, normal.openView, 10, ClickType.LEFT));
            runQueue(scheduler);
            check(campaignDonates.get() == 1 && normal.currentMenu().page == Page.CHAPTER, "CHAPTER goal click triggers campaignDonate & stays on CHAPTER");

            controller.onInventoryClick(click(normal, normal.openView, 45, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu().page == Page.WORLD, "CHAPTER BACK -> WORLD");

            controller.onInventoryClick(click(normal, normal.openView, 45, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu().page == Page.HOME, "WORLD BACK -> HOME");

            // HOME -> ACTIVITIES -> ACTIVITY_DETAIL -> DONATE -> BACK (ACTIVITIES) -> BACK (HOME)
            controller.onInventoryClick(click(normal, normal.openView, 16, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu().page == Page.ACTIVITIES, "HOME -> ACTIVITIES");

            controller.onInventoryClick(click(normal, normal.openView, 28, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu().page == Page.ACTIVITY_DETAIL, "ACTIVITIES -> ACTIVITY_DETAIL");

            controller.onInventoryClick(click(normal, normal.openView, 10, ClickType.LEFT));
            runQueue(scheduler);
            check(activityDonates.get() == 1, "ACTIVITY_DETAIL goal click triggers activityDonate");

            controller.onInventoryClick(click(normal, normal.openView, 45, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu().page == Page.ACTIVITIES, "ACTIVITY_DETAIL BACK -> ACTIVITIES");

            // HOME -> NOTICES (36 slots) -> REFRESH -> BACK -> CLOSE
            controller.handleMenuCommand(normal.proxy, new String[]{"notices"});
            check(normal.currentMenu().page == Page.NOTICES && normal.currentMenu().inventory.getSize() == 36, "/menu notices opens 36-slot NOTICES");
            int beforeRef = refreshCount.get();
            controller.onInventoryClick(click(normal, normal.openView, 8, ClickType.LEFT));
            runQueue(scheduler);
            check(refreshCount.get() == beforeRef + 1, "manual refresh triggers forceRefresh");

            controller.onInventoryClick(click(normal, normal.openView, 27, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu().page == Page.HOME, "NOTICES BACK -> HOME");

            controller.onInventoryClick(click(normal, normal.openView, 45, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu() == null, "HOME slot 45 CLOSE closes menu");

            // Aggregated CLAIM page claims expansion reward
            controller.handleMenuCommand(normal.proxy, new String[]{"claim"});
            check(normal.currentMenu().page == Page.CLAIM, "/menu claim opens CLAIM");
            controller.onInventoryClick(click(normal, normal.openView, 10, ClickType.LEFT));
            runQueue(scheduler);
            check(activityClaims.get() == 1, "CLAIM page triggers activityClaim");

            // Legacy /wq page routing compatibility
            controller.openLegacyPage(normal.proxy, "world", 0);
            check(normal.currentMenu().page == Page.WORLD, "legacy /wq world -> WORLD");
            controller.openLegacyPage(normal.proxy, "chapter", 2);
            check(normal.currentMenu().page == Page.CHAPTER && normal.currentMenu().chapter == 2, "legacy /wq chapter 2 -> CHAPTER 2");
            controller.openLegacyPage(normal.proxy, "history", 0);
            check(normal.currentMenu().page == Page.HONORS, "legacy /wq history -> HONORS");
            controller.openLegacyPage(normal.proxy, "claim", 0);
            check(normal.currentMenu().page == Page.CLAIM, "legacy /wq claim -> CLAIM");

            // === 6. Missing Optional Plugins + Throwing External Plugin API Isolation ===
            slimefunEnabled[0] = false;
            airdropEnabled[0] = false;
            landClaimEnabled[0] = false;
            tpaEnabled[0] = false;
            noticesEnabled[0] = false;
            controller.handleMenuCommand(normal.proxy, new String[0]);
            CampaignMenu degradedHome = normal.currentMenu();
            check(degradedHome != null && !degradedHome.actions.containsKey(14), "missing Slimefun hides slot 14 TECH cleanly");
            check(!degradedHome.actions.containsKey(31), "missing NoticeFeed hides slot 31 NOTICES cleanly");

            controller.handleMenuCommand(normal.proxy, new String[]{"tools"});
            CampaignMenu degradedTools = normal.currentMenu();
            check(degradedTools.actions.values().stream().noneMatch(a -> a.arg().equals("CLAIM_MENU")), "missing LandClaim hides claim tool");
            check(degradedTools.actions.values().stream().noneMatch(a -> a.kind() == ActionKind.CHAT_TPA), "missing TPHandler hides TPA tool");
            check(degradedTools.actions.values().stream().noneMatch(a -> a.arg().equals("AIRDROP_COMPASS")), "missing AirdropPro hides airdrop compass");

            // Throwing external command during click -> caught softly, problem() NEVER called, world unaffected
            normal.throwOnCommand = true;
            normal.messages.clear();
            controller.handleMenuCommand(normal.proxy, new String[]{"tasks"});
            controller.onInventoryClick(click(normal, normal.openView, 15, ClickType.LEFT)); // /quest
            runQueue(scheduler);
            check(!problemCalled.get(), "external plugin error NEVER calls problem()");
            check(normal.messages.stream().anyMatch(s -> s.contains("暂时不可用")), "player receives friendly degradation hint on hook crash");
            normal.throwOnCommand = false;

            // Right-click shortcuts & permission-denied on whitelisted commands & quest suggestion safety
            slimefunEnabled[0] = true;
            airdropEnabled[0] = true;
            landClaimEnabled[0] = true;
            tpaEnabled[0] = true;
            noticesEnabled[0] = true;

            normal.commandsRun.clear();
            controller.handleMenuCommand(normal.proxy, new String[0]);
            controller.onInventoryClick(click(normal, normal.openView, 10, ClickType.RIGHT)); // HOME TASKS right-click -> wq next
            runQueue(scheduler);
            check(normal.commandsRun.equals(List.of("wq next")), "HOME TASKS right-click runs wq next");

            controller.handleMenuCommand(normal.proxy, new String[0]);
            controller.onInventoryClick(click(normal, normal.openView, 29, ClickType.RIGHT)); // HOME HONORS right-click -> CLAIM
            runQueue(scheduler);
            check(normal.currentMenu() != null && normal.currentMenu().page == Page.CLAIM, "HOME HONORS right-click opens CLAIM");

            normal.commandsRun.clear();
            controller.handleMenuCommand(normal.proxy, new String[]{"activities"});
            controller.onInventoryClick(click(normal, normal.openView, 13, ClickType.RIGHT)); // AIRDROP_STATUS right-click -> airdrop compass
            runQueue(scheduler);
            check(normal.commandsRun.equals(List.of("airdrop compass")), "ACTIVITIES airdrop right-click runs airdrop compass");

            normal.commandsRun.clear();
            controller.handleMenuCommand(normal.proxy, new String[]{"tools"});
            controller.onInventoryClick(click(normal, normal.openView, 10, ClickType.RIGHT)); // CLAIM_MENU right-click -> claim info
            runQueue(scheduler);
            check(normal.commandsRun.equals(List.of("claim info")), "TOOLS claim right-click runs claim info");

            // Quest card click dispatches only the exact loaded quest name; native confirmation remains required.
            normal.commandsRun.clear();
            normal.messages.clear();
            controller.handleMenuCommand(normal.proxy, new String[]{"tasks"});
            controller.onInventoryClick(click(normal, normal.openView, 10, ClickType.LEFT)); // vol01 nextStory
            runQueue(scheduler);
            check(normal.commandsRun.equals(List.of("quests take 01-失联第一夜")),
                    "quest card dispatches exact loaded quest as current player");

            normal.messages.clear();
            controller.handleMenuCommand(normal.proxy, new String[]{"tasks"});
            controller.onInventoryClick(click(normal, normal.openView, 11, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.messages.stream().anyMatch(s->s.contains("SELECTED_OBJECTIVES_VOL02")), "active task opens exact selected objective");
            controller.handleMenuCommand(normal.proxy, new String[0]);
            controller.onInventoryClick(click(normal, normal.openView, 49, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.currentMenu()!=null && normal.currentMenu().page==Page.WEB, "web card opens individual link directory");
            // Whitelisted command permission check blocks unauthorized execution
            normal.commandsRun.clear();
            normal.messages.clear();
            normal.perms.put("quests.take", false);
            controller.handleMenuCommand(normal.proxy, new String[]{"tasks"});
            controller.onInventoryClick(click(normal, normal.openView, 10, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.commandsRun.isEmpty() && normal.currentMenu() != null && !normal.currentMenu().actions.containsKey(10),
                    "lacking quests.take disables nextStory slot action and blocks quest suggestion");
            normal.perms.remove("quests.take");

            // === 7. Manual Refresh Throttling (3s cooldown + busy unlock + quit cleanup) ===
            controller.handleMenuCommand(normal.proxy, new String[]{"notices"});
            int refBefore = refreshCount.get();
            clockMs[0] += 5_000L;
            controller.onInventoryClick(click(normal, normal.openView, 8, ClickType.LEFT));
            runQueue(scheduler);
            check(refreshCount.get() == refBefore + 1, "first manual refresh after cooldown succeeds");

            normal.messages.clear();
            clockMs[0] += 1_000L; // within 3s cooldown
            CampaignMenu throttledMenu = normal.currentMenu();
            controller.onInventoryClick(click(normal, normal.openView, 8, ClickType.LEFT));
            runQueue(scheduler);
            check(refreshCount.get() == refBefore + 1, "rapid manual refresh within 3s throttled");
            check(!throttledMenu.busy, "throttled refresh releases busy lock cleanly");
            check(normal.messages.stream().anyMatch(s -> s.contains("刷新过于频繁")), "throttled refresh sends hint");

            clockMs[0] += 2_500L; // total 3.5s elapsed
            controller.onInventoryClick(click(normal, normal.openView, 8, ClickType.LEFT));
            runQueue(scheduler);
            check(refreshCount.get() == refBefore + 2, "manual refresh succeeds after 3s cooldown");
            controller.onPlayerQuit(normal.id);

            // === 8. Stale / Unreadable Notice Status displays '状态暂不可确认' ===
            nowSec[0] = 1_800_000_500L; // >150s past checked_at -> stale!
            controller.handleMenuCommand(normal.proxy, new String[0]);
            var staleHome = renderedByInv.get(normal.currentMenu().inventory);
            check(staleHome.get(31).name().contains("状态暂不可确认")
                    && staleHome.get(31).lore().stream().anyMatch(l -> l.contains("状态暂不可确认")),
                    "stale status shows '状态暂不可确认' on HOME bell");
            controller.handleMenuCommand(normal.proxy, new String[]{"notices"});
            var staleNotice = renderedByInv.get(normal.currentMenu().inventory);
            check(staleNotice.get(4).lore().stream().anyMatch(l -> l.contains("状态暂不可确认")), "stale NOTICES header shows '状态暂不可确认'");
            check(staleNotice.get(10).name().contains("状态暂不可确认"), "stale announcement card shows '状态暂不可确认'");
            check(staleNotice.get(12).name().contains("状态暂不可确认") && staleNotice.get(12).material() == Material.GRAY_DYE,
                    "stale maintenance card shows '状态暂不可确认' (not green no-maintenance)");
            nowSec[0] = 1_800_000_000L;

            // === 9. JEG Unadaptable Fallback + /sfzh Compatibility ===
            // 9a. JEG present but not compatible -> left-click falls back to native guidance
            normal.commandsRun.clear();
            normal.messages.clear();
            jegPresent[0] = true;
            jegCompatible[0] = false;
            hasOwnedBook[0] = true;
            sfzhAvailable[0] = true;
            controller.handleMenuCommand(normal.proxy, new String[0]);
            controller.onInventoryClick(click(normal, normal.openView, 14, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.commandsRun.isEmpty() && normal.messages.stream().anyMatch(s -> s.contains("退回原生指引")),
                    "incompatible JEG falls back to native guidance");
            check(normal.messages.stream().anyMatch(s -> s.contains("/sfzh")),
                    "tech fallback hint offers /sfzh when available");

            // 9b. JEG compatible, owned book open fails at runtime -> falls back cleanly
            normal.messages.clear();
            jegCompatible[0] = true;
            ownedBookOpenSucceeds[0] = false;
            controller.handleMenuCommand(normal.proxy, new String[0]);
            controller.onInventoryClick(click(normal, normal.openView, 14, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.messages.stream().anyMatch(s -> s.contains("退回原生指引")),
                    "runtime JEG open failure falls back cleanly to native guidance");
            ownedBookOpenSucceeds[0] = true;

            // 9c. /sfzh tool compatibility (present vs absent)
            normal.messages.clear();
            normal.perms.put(MenuPolicy.PERM_SF_SEARCH, false); // even without /sf search perm, /sfzh enables search tool!
            controller.handleMenuCommand(normal.proxy, new String[]{"tools"});
            var toolsWithSfzh = renderedByInv.get(normal.currentMenu().inventory);
            check(toolsWithSfzh.get(12).lore().stream().anyMatch(l -> l.contains("/sfzh")), "TOOLS search button shows /sfzh when registered");
            controller.onInventoryClick(click(normal, normal.openView, 12, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.messages.stream().anyMatch(s -> s.contains("/sfzh")), "CHAT_TECH_SEARCH suggests /sfzh when available");
            normal.perms.remove(MenuPolicy.PERM_SF_SEARCH);

            sfzhAvailable[0] = false;
            normal.messages.clear();
            controller.handleMenuCommand(normal.proxy, new String[]{"tools"});
            controller.onInventoryClick(click(normal, normal.openView, 12, ClickType.LEFT));
            runQueue(scheduler);
            check(normal.messages.stream().noneMatch(s -> s.contains("/sfzh"))
                    && normal.messages.stream().anyMatch(s -> s.contains("/sf search")),
                    "when /sfzh absent, CHAT_TECH_SEARCH omits /sfzh and keeps /sf search");
        }

        System.out.println("HANDBOOK RUNTIME SIM TESTS TOTAL " + passed + " PASSED");
    }
}
