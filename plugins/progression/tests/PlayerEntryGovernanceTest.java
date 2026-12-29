package io.wasteland.progression;

import io.wasteland.progression.season.SeasonCompletionSource;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Focused P3 40-player entry governance tests (zero live server, pure JVM):
 * menu permissions, legacy aliases, distinct namespaces, console boundaries,
 * dangerous parameters, layered /cmd, and first-trigger reminder policy.
 */
public final class PlayerEntryGovernanceTest {
    private static int passed = 0;
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    private static final class Sender {
        final UUID id = UUID.randomUUID();
        final List<String> messages = new ArrayList<>();
        final List<String> commands = new ArrayList<>();
        final Map<String, Boolean> perms = new HashMap<>();
        final boolean op;
        final boolean console;
        final boolean player;
        CommandSender proxy;

        Sender(String name, boolean player, boolean op, boolean console) {
            this.player = player;
            this.op = op;
            this.console = console;
            this.perms.put(MenuPolicy.PERM_MENU, true);
            Class<?> iface = console ? org.bukkit.command.ConsoleCommandSender.class
                    : player ? Player.class : CommandSender.class;
            this.proxy = (CommandSender) Proxy.newProxyInstance(
                    CommandSender.class.getClassLoader(), new Class<?>[]{iface}, (p, m, a) -> {
                        switch (m.getName()) {
                            case "getUniqueId": return id;
                            case "getName": return name;
                            case "isOp": return op;
                            case "hasPermission":
                                String key = String.valueOf(a[0]);
                                return perms.getOrDefault(key, op);
                            case "sendMessage":
                                if (a != null && a.length > 0) {
                                    if (a[0] instanceof Component c) messages.add(PLAIN.serialize(c));
                                    else messages.add(String.valueOf(a[0]));
                                }
                                return null;
                            case "performCommand":
                                commands.add(String.valueOf(a[0]));
                                return true;
                            case "closeInventory": return null;
                            case "equals": return p == a[0];
                            case "hashCode": return System.identityHashCode(p);
                            case "toString": return "Sender(" + name + ")";
                            default: return defaultReturn(m.getReturnType());
                        }
                    });
        }

        List<String> plain() { return messages; }
    }

    private static Object defaultReturn(Class<?> rt) {
        if (rt == boolean.class) return false;
        if (rt == int.class) return 0;
        if (rt == long.class) return 0L;
        if (rt == double.class) return 0.0;
        if (rt == float.class) return 0f;
        return null;
    }

    private static final class FakeCompletion implements SeasonCompletionSource {
        int era = 0; int stage=1;
        final List<Integer> tracked = new ArrayList<>(List.of(1));
        final Set<Integer> completed = new HashSet<>();
        @Override public String activeSeasonId() { return "s1"; }
        @Override public int currentEra() { return era; }
        @Override public int currentDifficulty() { return Math.min(era, 3); }
        @Override public boolean isChapterCompleted(int ch) { return completed.contains(ch); }
        @Override public boolean isChapterOpen(int ch) { return tracked.contains(ch) && !completed.contains(ch); }
        @Override public boolean isEraReadyToAdvance() { return false; }
        @Override public int currentActiveStage(int ch) { return stage; }
        @Override public List<Integer> trackedChapters() { return List.copyOf(tracked); }
        @Override public EraTransitionState eraTransitionState() { return EraTransitionState.NONE; }
        @Override public boolean isPaused() { return false; }
        @Override public int nextChapterToOpen() { return 2; }
    }

    public static void main(String[] args) throws Exception {
        testMenuPermissionsAndSuggestOnly();
        testConsoleBoundaryAndDangerousParams();
        testAliasAndNamespaceGovernance();
        Path hintDir = args.length > 1 ? Path.of(args[1]) : Files.createTempDirectory("entry-hints-test");
        Files.createDirectories(hintDir);
        testFirstTriggerPolicy(hintDir);
        System.out.println("PLAYER ENTRY GOVERNANCE TESTS TOTAL " + passed + " PASSED");
    }

    private static void testMenuPermissionsAndSuggestOnly() {
        FakeCompletion comp = new FakeCompletion();
        Sender normal = new Sender("Normal", true, false, false);
        Sender whitelisted = new Sender("QA_WL", true, false, false);

        Sender denied = new Sender("NoMenu", true, false, false);
        denied.perms.put(MenuPolicy.PERM_MENU, false);
        SeasonEntryMenu publicOnly = new SeasonEntryMenu(comp, true, true, true, false, false, id -> false);
        publicOnly.handle(denied.proxy, new String[0]);
        check(denied.messages.stream().anyMatch(m -> m.contains("没有权限"))
                && denied.messages.stream().noneMatch(m -> m.contains("/wq status")),
                "lacking wasteland.menu cannot view season menu entries");
        check(publicOnly.tab(denied.proxy, new String[]{""}).isEmpty(), "lacking wasteland.menu gets empty season menu tab");

        publicOnly.handle(normal.proxy, new String[0]);
        String joined = String.join("\n", normal.messages);
        check(joined.contains("当前世界目标 /wq status") && joined.contains("中文指令查询 /cmd") && joined.contains("/menu rewards"),
                "start menu shows public entries and common direct commands");
        check(!joined.contains("/wq claim") && !joined.contains("/wq defense"), "non-whitelisted player never sees claim/defense entries");
        check(normal.commands.isEmpty(), "rendering menu executes no command");
        normal.messages.clear();
        publicOnly.handle(normal.proxy, new String[]{"world"});
        check(joined.equals(String.join("\n", normal.messages)), "legacy /menu world opens same start view");
        check(!publicOnly.tab(normal.proxy, new String[]{"w"}).contains("world"), "legacy world alias is hidden in suggestions");
        check(publicOnly.tab(normal.proxy, new String[]{""}).equals(List.of("start", "rewards", "help")), "normal tab only public subcommands");
        normal.messages.clear();
        publicOnly.handle(normal.proxy, new String[]{"more"});
        check(String.join("\n", normal.messages).contains("没有可用"), "normal /menu more denied");
        publicOnly.handle(normal.proxy, new String[]{"rewards", "claim"});
        check(normal.commands.isEmpty(), "normal /menu rewards claim does not execute");

        SeasonEntryMenu qaMenu = new SeasonEntryMenu(comp, true, true, true, true, true, id -> id.equals(whitelisted.id));
        qaMenu.handle(whitelisted.proxy, new String[]{"more"});
        String qaJoined = String.join("\n", whitelisted.messages);
        check(qaJoined.contains("提交物资 donate") && !qaJoined.contains("防守入口"), "whitelisted sees only open-stage actions");
        check(!qaJoined.contains("console") && !qaJoined.contains("season reconcile"), "no console/admin text leaked in player menu");
        check(whitelisted.commands.isEmpty(), "clickable suggestions do not auto-run dangerous actions");
        check(qaMenu.tab(whitelisted.proxy, new String[]{"more", "d"}).equals(List.of("donate", "deliver")), "whitelisted more tab filters unavailable defense");
        check(!qaMenu.tab(whitelisted.proxy, new String[]{"more", ""}).contains("season"), "console-only season hidden from player tab");
        comp.tracked.add(4);comp.completed.add(1);comp.stage=3;whitelisted.messages.clear();qaMenu.handle(whitelisted.proxy,new String[]{"more"});check(String.join("\n",whitelisted.messages).contains("防守入口"),"actual open C4 stage3 defense exposed");
    }

    private static void testConsoleBoundaryAndDangerousParams() {
        FakeCompletion comp = new FakeCompletion();
        Sender console = new Sender("CONSOLE", false, true, true);
        SeasonEntryMenu menu = new SeasonEntryMenu(comp, true, true, true, true, true, id -> true);
        menu.handle(console.proxy, new String[0]);
        check(String.join("\n", console.messages).contains("当前世界目标 /wq status"), "console /menu prints safe guidance, not inventory");
        check(console.commands.isEmpty(), "console /menu executes no player command");
        check(menu.tab(console.proxy, new String[]{""}).isEmpty(), "console gets no player menu tab (no op/admin suggestions)");

        Sender p = new Sender("Player", true, false, false);
        menu.handle(p.proxy, new String[]{"rewards", "claim", "extra", ";op"}); // malformed/dangerous extra ignored
        check(p.commands.isEmpty(), "extra dangerous params rejected without execution");
        p.messages.clear();
        SeasonEntryMenu normalMenu = new SeasonEntryMenu(comp, true, true, true, true, true, id -> false);
        normalMenu.handle(p.proxy, new String[]{"more", "donate"}); // not whitelisted => denied
        check(p.commands.isEmpty(), "non-whitelisted dangerous action denied");
        check(String.join("\n", p.messages).contains("没有可用"), "denial message is non-leaky");

        Sender wl = new Sender("WL", true, false, false);
        SeasonEntryMenu wlMenu = new SeasonEntryMenu(comp, true, true, true, true, true, id -> id.equals(wl.id));
        wlMenu.handle(wl.proxy, new String[]{"more", "donate"});
        check(wl.commands.isEmpty(), "sensitive donation entry only SUGGESTs and never auto-submits");
        check(String.join("\n", wl.messages).contains("/wq donate"), "sensitive donation entry remains clickable suggestion");
        wl.messages.clear();
        wlMenu.handle(wl.proxy, new String[]{"rewards", "list"});
        check(wl.commands.isEmpty() && String.join("\n", wl.messages).contains("/wq rewards"),
                "rewards list is SUGGEST-only and preserves original command for player confirmation");
        wl.messages.clear();
        wlMenu.handle(wl.proxy, new String[]{"rewards", "claim"});
        check(wl.commands.isEmpty() && String.join("\n", wl.messages).contains("敏感操作"),
                "claim entry never auto-claims even for allowed player");
        wl.messages.clear();
        wlMenu.handle(wl.proxy, new String[]{"more", "next"});
        check(wl.commands.isEmpty() && String.join("\n", wl.messages).contains("/wq next"),
                "more next is SUGGEST-only and does not auto-run");
    }

    private static void testAliasAndNamespaceGovernance() {
        // Aliases remain manually executable; non-OP raw command tree completes only canonical + useful native roots.
        List<String> normalTree = new ArrayList<>(List.of(
                "menu", "handbook", "worldquest", "wq", "wastelandprogression:menu", "wastelandprogression:wq",
                "tpa", "tphandler:tpa", "claim", "landclaim:claim", "unclaim", "landclaim:unclaim",
                "landclaim:warps", "customplugin:unique_only", "otherplugin:claim",
                "tphandler:tphandler", "tphandler:tph", "tph", "tphandler", "delhome", "deathchest",
                "feedback", "wastelandprogression:feedback"));
        NonOpCommandTreeFilter.filterCommands(normalTree, false, true, true, true, true, true,
                Map.of("handbook", "menu", "worldquest", "wq"), Set.of("handbook","worldquest","wastelandprogression:menu","wastelandprogression:wq","wastelandprogression:feedback","tphandler:tpa","landclaim:claim","landclaim:unclaim"));
        check(!normalTree.contains("handbook"), "non-OP completion hides redundant own alias handbook");
        check(!normalTree.contains("worldquest"), "non-OP completion hides redundant own alias worldquest");
        check(normalTree.contains("menu") && normalTree.contains("wq"), "canonical menu and wq remain");
        check(!normalTree.contains("wastelandprogression:menu") && !normalTree.contains("wastelandprogression:wq")
                && !normalTree.contains("wastelandprogression:feedback"), "redundant own namespace hidden when short root exists");
        check(normalTree.contains("tpa") && normalTree.contains("claim") && normalTree.contains("unclaim")
                && normalTree.contains("feedback"), "native TPHandler/LandClaim/feedback roots preserved");
        check(!normalTree.contains("tphandler:tpa") && !normalTree.contains("landclaim:claim")
                && !normalTree.contains("landclaim:unclaim"), "redundant namespaces with real short root hidden for non-OP");
        check(normalTree.contains("landclaim:warps") && normalTree.contains("customplugin:unique_only") && normalTree.contains("otherplugin:claim"),
                "unique namespaced commands with no short root are never dropped");
        check(!normalTree.contains("delhome") && !normalTree.contains("deathchest") && !normalTree.contains("tphandler")
                && !normalTree.contains("tph") && !normalTree.contains("tphandler:tphandler") && !normalTree.contains("tphandler:tph"),
                "disabled/admin TPHandler entries hidden for non-OP only");

        List<String> noMenuPerm = new ArrayList<>(List.of("menu", "handbook", "wq"));
        NonOpCommandTreeFilter.filterCommands(noMenuPerm, false, false, true, false, false, false, Map.of(), Set.of());
        check(!noMenuPerm.contains("menu") && !noMenuPerm.contains("handbook") && noMenuPerm.contains("wq"),
                "menu completion hidden when player lacks wasteland.menu, others untouched");

        List<String> opTree = new ArrayList<>(List.of("menu", "handbook", "worldquest", "wastelandprogression:menu",
                "tphandler:tph", "delhome"));
        NonOpCommandTreeFilter.filterCommands(opTree, true, true, true, true, true, true, Map.of("handbook", "menu"), Set.of("handbook"));
        check(opTree.size() == 6, "OP command tree untouched");

        // The filter is completion-only: manual alias execution is outside it and remains available.
        check(!NonOpCommandTreeFilter.conservativeDefault().equals(null), "conservative filter available for registration");
    }

    private static void testFirstTriggerPolicy(Path dir) throws Exception {
        UUID a = UUID.randomUUID();
        Path file = dir.resolve("entry-hints.tsv");
        FirstEntryHint hint = new FirstEntryHint(file);
        check(hint.claimOnce(a, FirstEntryHint.Kind.REWARD_COUPON, 1_000L, true), "first reward coupon hint fires once");
        check(!hint.claimOnce(a, FirstEntryHint.Kind.REWARD_COUPON, 2_000L, true), "duplicate reward coupon hint suppressed");
        check(hint.claimOnce(a, FirstEntryHint.Kind.LAND_CLAIM, 3_000L, true), "first land claim hint fires independently");
        check(!hint.claimOnce(UUID.randomUUID(), FirstEntryHint.Kind.QUEST_COMPLETE, 4_000L, false), "failed/non-success path never fires hint");
        check(Files.readString(file).contains("REWARD_COUPON|" + a), "dedupe is persisted in plugin-owned hint file");
        FirstEntryHint reloaded = new FirstEntryHint(file);
        check(!reloaded.claimOnce(a, FirstEntryHint.Kind.REWARD_COUPON, 5_000L, true), "persisted dedupe survives reload");
        check(hint.peek(FirstEntryHint.Kind.REWARD_COUPON).startsWith("首次奖励已到账") && hint.peek(FirstEntryHint.Kind.REWARD_COUPON).contains("/menu rewards"),
                "reward reminder is single short clickable prompt");
        check(hint.peek(FirstEntryHint.Kind.LAND_CLAIM).contains("/menu") && hint.peek(FirstEntryHint.Kind.LAND_CLAIM).contains("/claim"),
                "land claim reminder keeps native entry without bypassing permission");
        check(hint.peek(FirstEntryHint.Kind.QUEST_COMPLETE).contains("/menu") && hint.peek(FirstEntryHint.Kind.QUEST_COMPLETE).contains("/cmd"),
                "quest reminder points to menu/cmd without long manual");
    }
}
