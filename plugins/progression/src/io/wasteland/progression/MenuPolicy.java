package io.wasteland.progression;

import java.util.*;

/**
 * Pure policy layer for the Survivor Handbook (/menu):
 * fixed action enum, explicit command/URL whitelists, permission rules,
 * click guards, progressive home layout, and multi-page back navigation.
 * Zero Bukkit runtime dependency so every rule is unit-testable directly.
 */
final class MenuPolicy {
    static final String GUIDE_HOST = "https://guide.example.invalid";
    static final String PERM_MENU = "wasteland.menu";
    static final String PERM_SF_OPEN_GUIDE = "slimefun.command.open_guide";
    static final String PERM_SF_GUIDE = "slimefun.command.guide";
    static final String PERM_SF_SEARCH = "slimefun.command.search";
    static final long REFRESH_COOLDOWN_MS = 3000L;

    enum Page {
        HOME,
        TASKS,
        WORLD,
        CHAPTER,
        REGIONS,
        REGION_DETAIL,
        ACTIVITIES,
        ACTIVITY_DETAIL,
        HONORS,
        CLAIM,
        NOTICES,
        TOOLS,
        WEB
    }

    enum ActionKind {
        OPEN_PAGE,
        OPEN_CHAPTER,
        OPEN_ACTIVITY,
        OPEN_REGION,
        BACK,
        REFRESH,
        CLOSE,
        CAMPAIGN_DONATE,
        CAMPAIGN_REPORT,
        CAMPAIGN_CLAIM,
        CAMPAIGN_ADVANCE,
        CAMPAIGN_HISTORY_TEXT,
        ACTIVITY_DONATE,
        ACTIVITY_REPORT,
        ACTIVITY_CLAIM,
        REGION_DONATE,
        REGION_REPORT,
        REGION_CLAIM,
        REGION_SUPPLY,
        REGION_REPLAY,
        REGION_HONORS,
        TECH_GUIDE,
        WHITELIST_CMD,
        WHITELIST_URL,
        SUGGEST_QUEST,
        QUEST_DETAIL,
        CHAT_FEEDBACK,
        CHAT_TPA,
        CHAT_TECH_SEARCH,
        CHAT_WEB_HUB
    }

    record MenuAction(ActionKind kind, String arg) {
        MenuAction {
            Objects.requireNonNull(kind, "kind");
            arg = arg == null ? "" : arg;
        }
        static MenuAction openPage(Page page) { return new MenuAction(ActionKind.OPEN_PAGE, page.name()); }
        static MenuAction openChapter(int chapter) { return new MenuAction(ActionKind.OPEN_CHAPTER, Integer.toString(chapter)); }
        static MenuAction openActivity(String cycleKey) { return new MenuAction(ActionKind.OPEN_ACTIVITY, cycleKey); }
        static MenuAction openRegion(String regionId) { return new MenuAction(ActionKind.OPEN_REGION, regionId); }
        static MenuAction regionGoal(ActionKind kind, String regionId, String goalKey) {
            if (kind != ActionKind.REGION_DONATE && kind != ActionKind.REGION_REPORT) {
                throw new IllegalArgumentException("unsupported region goal action");
            }
            return new MenuAction(kind, regionId + "|" + goalKey);
        }
        static MenuAction regionClaim(String regionId, String receiptKey) {
            return new MenuAction(ActionKind.REGION_CLAIM, regionId + "|" + receiptKey);
        }
        static MenuAction regionSupply(String regionId) { return new MenuAction(ActionKind.REGION_SUPPLY, regionId); }
        static MenuAction regionReplay(String regionId) { return new MenuAction(ActionKind.REGION_REPLAY, regionId); }
        static MenuAction regionHonors(String regionId) { return new MenuAction(ActionKind.REGION_HONORS, regionId); }
        static MenuAction back() { return new MenuAction(ActionKind.BACK, ""); }
        static MenuAction refresh() { return new MenuAction(ActionKind.REFRESH, ""); }
        static MenuAction close() { return new MenuAction(ActionKind.CLOSE, ""); }
        static MenuAction command(AllowedCommand cmd) { return new MenuAction(ActionKind.WHITELIST_CMD, cmd.name()); }
        static MenuAction url(AllowedUrl url) { return new MenuAction(ActionKind.WHITELIST_URL, url.name()); }
        static MenuAction techGuide() { return new MenuAction(ActionKind.TECH_GUIDE, ""); }
        static MenuAction suggestQuest(String questId) { return new MenuAction(ActionKind.SUGGEST_QUEST, questId); }
        static MenuAction questDetail(String questId) { return new MenuAction(ActionKind.QUEST_DETAIL, questId); }
        static MenuAction activityGoal(ActionKind kind, String cycleKey, String goalId) {
            if (kind != ActionKind.ACTIVITY_DONATE && kind != ActionKind.ACTIVITY_REPORT) {
                throw new IllegalArgumentException("unsupported activity goal action");
            }
            return new MenuAction(kind, cycleKey + "|" + goalId);
        }
    }

    /** Explicit compile-time whitelist of fixed player commands (no arbitrary concatenation, no blacklist). */
    enum AllowedCommand {
        WQ_NEXT("wq next", null, false),
        WQ_DAILY("wq daily", null, false),
        WQ_ACTIVITIES("wq activities", null, false),
        WQ_TITLES("wq titles", null, false),
        WQ_STATUS("wq status", null, false),
        WQ_REWARDS("wq rewards", null, false),
        QUEST_CURRENT("quest", "quests.quest", false),
        QUESTS_LIST("quests list", "quests.list", false),
        QUESTS_STATS("quests stats", "quests.stats", false),
        QUESTS_JOURNAL("quests journal", "quests.journal", false),
        CAMP_HOME("home", "tphandler.home", false),
        CAMP_SET("sethome", "tphandler.sethome", false),
        CAMP_STATUS("camp status", "wasteland.camp", false),
        SF_GUIDE("sf guide", PERM_SF_GUIDE, false),
        SF_OPEN_GUIDE("sf open_guide", PERM_SF_OPEN_GUIDE, true),
        CLAIM_MENU("claim menu", "landclaim.menu", true),
        CLAIM_INFO("claim info", "landclaim.info", false),
        AIRDROP_STATUS("airdrop status", "airdrop.user", false),
        AIRDROP_COMPASS("airdrop compass", "airdrop.user", false),
        AIRDROP_PREVIEW_COMMON("airdrop preview COMMON", "airdrop.user", true),
        AIRDROP_PREVIEW_RARE("airdrop preview RARE", "airdrop.user", true),
        AIRDROP_PREVIEW_MYTHIC("airdrop preview MYTHIC", "airdrop.user", true),
        AIRDROP_PREVIEW_LEGENDARY("airdrop preview LEGENDARY", "airdrop.user", true),
        AIRDROP_TOP("airdrop top", "airdrop.user", false);

        private final String literal;
        private final String permission;
        private final boolean opensExternalGui;

        AllowedCommand(String literal, String permission, boolean opensExternalGui) {
            this.literal = literal;
            this.permission = permission;
            this.opensExternalGui = opensExternalGui;
        }

        String literal() { return literal; }
        String permission() { return permission; }
        boolean opensExternalGui() { return opensExternalGui; }

        static Optional<AllowedCommand> resolve(String name) {
            if (name == null || name.isBlank()) return Optional.empty();
            try { return Optional.of(AllowedCommand.valueOf(name)); }
            catch (IllegalArgumentException ex) { return Optional.empty(); }
        }

        static AllowedCommand airdropPreviewForDifficulty(int difficulty) {
            return switch (Math.max(0, Math.min(3, difficulty))) {
                case 0 -> AIRDROP_PREVIEW_COMMON;
                case 1 -> AIRDROP_PREVIEW_RARE;
                case 2 -> AIRDROP_PREVIEW_MYTHIC;
                default -> AIRDROP_PREVIEW_LEGENDARY;
            };
        }
    }

    /** Explicit compile-time whitelist of public guide URLs under GUIDE_HOST. */
    enum AllowedUrl {
        HOME("/guide-zh.html", "玩家手册首页"),
        START("/guide/start.html", "新手入门与客户端"),
        PLAY("/guide/play.html", "玩法总览"),
        MECHANICS("/guide/mechanics.html", "生存机制"),
        QUESTS("/guide/quests.html", "任务图鉴"),
        WORLD("/guide/world.html", "实时世界进度"),
        EVENTS("/guide/events.html", "事件与活动日历"),
        TECH("/tech-zh.html", "科技索引"),
        COMMANDS("/guide/commands.html", "命令速查"),
        CHANGELOG("/guide/changelog.html", "更新日志"),
        FEEDBACK("/guide/feedback.html", "反馈公示"),
        MAP("/", "网页地图");

        private final String path;
        private final String label;

        AllowedUrl(String path, String label) {
            this.path = path;
            this.label = label;
        }

        String path() { return path; }
        String label() { return label; }
        String fullUrl() { return GUIDE_HOST + path; }

        static Optional<AllowedUrl> resolve(String name) {
            if (name == null || name.isBlank()) return Optional.empty();
            try { return Optional.of(AllowedUrl.valueOf(name)); }
            catch (IllegalArgumentException ex) { return Optional.empty(); }
        }

        static Optional<AllowedUrl> byPath(String path) {
            if (path == null || path.isBlank()) return Optional.empty();
            for (AllowedUrl u : values()) {
                if (u.path.equals(path)) return Optional.of(u);
            }
            return Optional.empty();
        }
    }

    /**
     * Decision for opening the Slimefun / JEG tech guide without bypassing native permissions or book requirements.
     */
    enum TechOpenMode {
        UNAVAILABLE,
        OPEN_VIA_PERMISSION,
        OPEN_WITH_OWNED_BOOK,
        GIVE_BOOK_VIA_CMD,
        FALLBACK_HINT
    }

    static TechOpenMode decideTechOpen(
            boolean slimefunEnabled,
            boolean worldEnabled,
            boolean jegPresent,
            boolean jegCompatible,
            boolean hasOpenGuidePerm,
            boolean hasSurvivalBook,
            boolean hasGuidePerm,
            boolean rightClick) {
        if (!slimefunEnabled || !worldEnabled) return TechOpenMode.UNAVAILABLE;
        if (rightClick) return hasGuidePerm ? TechOpenMode.GIVE_BOOK_VIA_CMD : TechOpenMode.FALLBACK_HINT;
        if (jegPresent && !jegCompatible) return TechOpenMode.FALLBACK_HINT;
        if (hasOpenGuidePerm) return TechOpenMode.OPEN_VIA_PERMISSION;
        if (hasSurvivalBook) return TechOpenMode.OPEN_WITH_OWNED_BOOK;
        if (hasGuidePerm) return TechOpenMode.GIVE_BOOK_VIA_CMD;
        return TechOpenMode.FALLBACK_HINT;
    }

    /** Returns remaining milliseconds to wait before the next manual refresh is allowed (0 = allowed now). */
    static long refreshWaitMillis(long lastRefreshMs, long nowMs) {
        if (lastRefreshMs == Long.MIN_VALUE || nowMs < lastRefreshMs) return 0L;
        long elapsed = nowMs - lastRefreshMs;
        return elapsed >= REFRESH_COOLDOWN_MS ? 0L : (REFRESH_COOLDOWN_MS - elapsed);
    }

    enum ClickDecision {
        IGNORE,
        CANCEL_ONLY,
        EXECUTE
    }

    static ClickDecision evaluateClick(
            boolean topIsMenu,
            boolean isPlayer,
            boolean ownerMatches,
            boolean busy,
            int rawSlot,
            int topSize,
            boolean isLeftOrRight,
            boolean hasAction) {
        if (!topIsMenu) return ClickDecision.IGNORE;
        if (!isPlayer || !ownerMatches || busy || rawSlot < 0 || rawSlot >= topSize || !isLeftOrRight || !hasAction) {
            return ClickDecision.CANCEL_ONLY;
        }
        return ClickDecision.EXECUTE;
    }

    static Page parentOf(Page page) {
        if (page == null) return Page.HOME;
        return switch (page) {
            case HOME -> Page.HOME;
            case CHAPTER -> Page.WORLD;
            case REGION_DETAIL -> Page.REGIONS;
            case ACTIVITY_DETAIL -> Page.ACTIVITIES;
            case TASKS, WORLD, REGIONS, ACTIVITIES, HONORS, CLAIM, NOTICES, TOOLS, WEB -> Page.HOME;
        };
    }

    static Optional<Page> parseSubcommand(String arg) {
        if (arg == null || arg.isBlank()) return Optional.of(Page.HOME);
        return switch (arg.toLowerCase(Locale.ROOT)) {
            case "home", "menu" -> Optional.of(Page.HOME);
            case "tasks", "task", "daily", "quests" -> Optional.of(Page.TASKS);
            case "world", "campaign" -> Optional.of(Page.WORLD);
            case "regions", "region" -> Optional.of(Page.REGIONS);
            case "activities", "activity", "intel" -> Optional.of(Page.ACTIVITIES);
            case "honors", "honor", "history" -> Optional.of(Page.HONORS);
            case "claim", "rewards" -> Optional.of(Page.CLAIM);
            case "notices", "notice", "news" -> Optional.of(Page.NOTICES);
            case "tools", "tool", "guide" -> Optional.of(Page.TOOLS);
            default -> Optional.empty();
        };
    }

    static List<String> menuTabCompletions(String prefix) {
        String p = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        return List.of("tasks", "world", "regions", "activities", "honors", "claim", "notices", "tools")
                .stream().filter(x -> x.startsWith(p)).toList();
    }

    static boolean isSafeQuestName(String name) {
        if (name == null || name.isBlank() || name.length() > 64) return false;
        return name.codePoints().noneMatch(c -> c < 32 || (c >= 127 && c <= 159) || c == 167 || c == '/');
    }

    static boolean isValidToken(String s) {
        return s != null && s.matches("[A-Za-z0-9_-]{1,128}");
    }

    static List<String> wrapLore(String colorPrefix, String text, int maxCharsPerLine) {
        if (text == null || text.isBlank()) return List.of();
        int width = Math.max(8, maxCharsPerLine);
        List<String> out = new ArrayList<>();
        String clean = text.replace('\r', ' ').replace('\n', ' ').strip();
        int i = 0;
        while (i < clean.length() && out.size() < 6) {
            int end = Math.min(clean.length(), i + width);
            out.add(colorPrefix + clean.substring(i, end));
            i = end;
        }
        if (i < clean.length() && !out.isEmpty()) {
            int last = out.size() - 1;
            String s = out.get(last);
            out.set(last, (s.length() > 2 ? s.substring(0, s.length() - 1) : s) + "…");
        }
        return out;
    }

    enum HomeEntry {
        TASKS, WORLD, REGIONS, TECH, ACTIVITIES, HONORS, NOTICES, TOOLS, CLAIM
    }

    record FeatureFlags(
            boolean onboarding,
            boolean questsAvailable,
            boolean slimefunAvailable,
            boolean activitiesAvailable,
            boolean noticesAvailable,
            boolean hasAnyHonor,
            int claimableCount,
            boolean regionsAvailable) {
        FeatureFlags(
                boolean onboarding,
                boolean questsAvailable,
                boolean slimefunAvailable,
                boolean activitiesAvailable,
                boolean noticesAvailable,
                boolean hasAnyHonor,
                int claimableCount) {
            this(onboarding, questsAvailable, slimefunAvailable, activitiesAvailable, noticesAvailable, hasAnyHonor, claimableCount, false);
        }
    }

    /**
     * Deterministic 54-slot home page placement:
     * - Newcomers see basic entries first on Row 1 (Tasks, World, Tech if installed, Tools).
     * - Uninstalled/unavailable features are naturally omitted.
     * - When regions are enabled (P1-B+), slot 40 (Row 4 center) surfaces the unified Region Restoration entry
     *   without shifting any existing 0.7.1 slots; when disabled, layout is bit-for-bit identical to 0.7.1.
     */
    static Map<Integer, HomeEntry> planHome(FeatureFlags f) {
        Map<Integer, HomeEntry> slots = new LinkedHashMap<>();
        if (f.onboarding()) {
            if (f.questsAvailable()) slots.put(10, HomeEntry.TASKS);
            slots.put(12, HomeEntry.WORLD);
            if (f.slimefunAvailable()) slots.put(14, HomeEntry.TECH);
            slots.put(16, HomeEntry.TOOLS);

            if (f.noticesAvailable()) slots.put(29, HomeEntry.NOTICES);
            if (f.activitiesAvailable()) slots.put(31, HomeEntry.ACTIVITIES);
            if (f.claimableCount() > 0 || f.hasAnyHonor()) {
                slots.put(33, HomeEntry.HONORS);
                if (f.claimableCount() > 0) slots.put(48, HomeEntry.CLAIM);
            } else {
                slots.put(48, HomeEntry.HONORS);
            }
            if (f.regionsAvailable()) slots.put(40, HomeEntry.REGIONS);
        } else {
            if (f.questsAvailable()) slots.put(10, HomeEntry.TASKS);
            slots.put(12, HomeEntry.WORLD);
            if (f.slimefunAvailable()) slots.put(14, HomeEntry.TECH);
            if (f.activitiesAvailable()) slots.put(16, HomeEntry.ACTIVITIES);

            slots.put(29, HomeEntry.HONORS);
            if (f.noticesAvailable()) slots.put(31, HomeEntry.NOTICES);
            slots.put(33, HomeEntry.TOOLS);
            if (f.regionsAvailable()) slots.put(40, HomeEntry.REGIONS);

            slots.put(48, HomeEntry.CLAIM);
        }
        return Collections.unmodifiableMap(slots);
    }

    private MenuPolicy() {}
}
