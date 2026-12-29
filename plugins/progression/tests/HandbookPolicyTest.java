package io.wasteland.progression;

import io.wasteland.progression.MenuPolicy.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;

/**
 * Pure-Java unit tests for Survivor Handbook policies, whitelists, tech-guide permissions,
 * progressive visibility, click guards, multi-page back stack, and cached NoticeFeed.
 */
public final class HandbookPolicyTest {
    private static int passed = 0;

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    public static void main(String[] args) throws Exception {
        Path tmpDir = Path.of(args[0]);
        Files.createDirectories(tmpDir);

        testWhitelists();
        testTechPermissions();
        testClickGuardMatrix();
        testNavigationAndSubcommands();
        testProgressiveHomeLayout();
        testNoticeFeedCacheAndValidation(tmpDir);
        testCampaignFingerprintUnchanged(Path.of(args[1]));

        System.out.println("HANDBOOK POLICY TESTS TOTAL " + passed + " PASSED");
    }

    private static void testWhitelists() {
        // Explicit command whitelist accepts only enum constants and never arbitrary strings
        check(AllowedCommand.resolve("WQ_NEXT").isPresent(), "whitelist accepts WQ_NEXT");
        check(AllowedCommand.resolve("CLAIM_MENU").isPresent(), "whitelist accepts CLAIM_MENU");
        check(AllowedCommand.resolve("SF_OPEN_GUIDE").orElseThrow().permission().equals("slimefun.command.open_guide"),
                "sf open_guide requires slimefun.command.open_guide");
        check(AllowedCommand.resolve("SF_GUIDE").orElseThrow().permission().equals("slimefun.command.guide"),
                "sf guide requires slimefun.command.guide");
        check(AllowedCommand.resolve("op player").isEmpty(), "whitelist rejects arbitrary op string");
        check(AllowedCommand.resolve("feedbackadmin show F-1").isEmpty(), "whitelist rejects console admin cmd");
        check(AllowedCommand.resolve("worldquest pause").isEmpty(), "whitelist rejects wq pause");
        check(AllowedCommand.resolve("").isEmpty(), "whitelist rejects blank");
        check(AllowedCommand.resolve(null).isEmpty(), "whitelist rejects null");

        // Ensure no whitelisted command contains privileged/admin verbs or injection chars
        for (AllowedCommand c : AllowedCommand.values()) {
            String lit = c.literal();
            check(!lit.contains(";") && !lit.contains("\n") && !lit.startsWith("/"), "clean command literal " + c);
            check(!lit.startsWith("op") && !lit.startsWith("stop") && !lit.startsWith("feedbackadmin")
                    && !lit.contains("cheat") && !lit.contains("admin"), "no privileged command in whitelist " + c);
        }

        // Era-matched airdrop preview command
        check(AllowedCommand.airdropPreviewForDifficulty(0) == AllowedCommand.AIRDROP_PREVIEW_COMMON, "era 1 preview COMMON");
        check(AllowedCommand.airdropPreviewForDifficulty(1) == AllowedCommand.AIRDROP_PREVIEW_RARE, "era 2 preview RARE");
        check(AllowedCommand.airdropPreviewForDifficulty(2) == AllowedCommand.AIRDROP_PREVIEW_MYTHIC, "era 3 preview MYTHIC");
        check(AllowedCommand.airdropPreviewForDifficulty(3) == AllowedCommand.AIRDROP_PREVIEW_LEGENDARY, "era 4 preview LEGENDARY");

        // Explicit URL whitelist
        check(AllowedUrl.resolve("HOME").orElseThrow().fullUrl().equals("https://guide.example.invalid/guide-zh.html"), "whitelisted HOME URL");
        check(AllowedUrl.byPath("/guide/changelog.html").isPresent(), "path lookup /guide/changelog.html");
        check(AllowedUrl.byPath("https://evil.example/phish").isEmpty(), "reject external URL");
        check(AllowedUrl.byPath("/../secret").isEmpty(), "reject traversal path");
        check(AllowedUrl.resolve("https://evil.example").isEmpty(), "reject arbitrary URL enum");

        // Quest name safety (used only for ClickEvent.suggestCommand)
        check(MenuPolicy.isSafeQuestName("01-失联第一夜"), "valid Chinese quest name");
        check(!MenuPolicy.isSafeQuestName("/op hacker"), "reject slash in quest name");
        check(!MenuPolicy.isSafeQuestName("bad\n/op me"), "reject newline in quest name");
        check(!MenuPolicy.isSafeQuestName("§cspoof"), "reject section color in quest name");
    }

    private static void testTechPermissions() {
        // Normal player WITHOUT open_guide AND WITHOUT book -> MUST NOT open booklessly!
        check(MenuPolicy.decideTechOpen(true, true, true, true, false, false, true, false) == TechOpenMode.GIVE_BOOK_VIA_CMD,
                "normal player without book gets /sf guide (no bookless bypass)");
        // Normal player WITHOUT open_guide, WITH owned survival book -> opens owned book natively (SURVIVAL_MODE)
        check(MenuPolicy.decideTechOpen(true, true, true, true, false, true, true, false) == TechOpenMode.OPEN_WITH_OWNED_BOOK,
                "normal player carrying book opens via native event");
        // Vanilla Slimefun (without JEG) + owned survival book -> opens natively
        check(MenuPolicy.decideTechOpen(true, true, false, true, false, true, true, false) == TechOpenMode.OPEN_WITH_OWNED_BOOK,
                "vanilla Slimefun (no JEG) with owned book opens natively");
        // JEG present but NOT reliably adaptable -> left-click falls back to native guidance (never blocks)
        check(MenuPolicy.decideTechOpen(true, true, true, false, true, true, true, false) == TechOpenMode.FALLBACK_HINT,
                "JEG incompatible falls back to native guidance even with open_guide/book");
        // JEG present but NOT adaptable -> right-click still allows /sf guide if permitted
        check(MenuPolicy.decideTechOpen(true, true, true, false, false, false, true, true) == TechOpenMode.GIVE_BOOK_VIA_CMD,
                "JEG incompatible right-click still allows /sf guide");
        // Normal player right-clicking even with book -> gives book if permitted
        check(MenuPolicy.decideTechOpen(true, true, true, true, false, true, true, true) == TechOpenMode.GIVE_BOOK_VIA_CMD,
                "right click requests physical book via /sf guide");
        // OP / player WITH slimefun.command.open_guide -> opens via /sf open_guide (SURVIVAL_MODE)
        check(MenuPolicy.decideTechOpen(true, true, true, true, true, false, true, false) == TechOpenMode.OPEN_VIA_PERMISSION,
                "open_guide permission uses /sf open_guide");
        // Restricted player lacking both open_guide & guide perms, no book -> fallback hint (never bypasses)
        check(MenuPolicy.decideTechOpen(true, true, true, true, false, false, false, false) == TechOpenMode.FALLBACK_HINT,
                "restricted player gets fallback hint");
        // Slimefun disabled or world disabled -> unavailable (even for OP)
        check(MenuPolicy.decideTechOpen(false, true, true, true, true, true, true, false) == TechOpenMode.UNAVAILABLE,
                "Slimefun disabled -> UNAVAILABLE");
        check(MenuPolicy.decideTechOpen(true, false, true, true, true, true, true, false) == TechOpenMode.UNAVAILABLE,
                "Slimefun world disabled -> UNAVAILABLE");

        // Manual refresh throttling rules
        check(MenuPolicy.refreshWaitMillis(Long.MIN_VALUE, 10_000L) == 0L, "first manual refresh allowed");
        check(MenuPolicy.refreshWaitMillis(10_000L, 10_500L) == 2500L, "manual refresh throttled within cooldown");
        check(MenuPolicy.refreshWaitMillis(10_000L, 13_000L) == 0L, "manual refresh allowed once cooldown elapsed");
        check(MenuPolicy.refreshWaitMillis(10_000L, 9_000L) == 0L, "clock rollback does not permanently lock refresh");
    }

    private static void testClickGuardMatrix() {
        // Non-menu inventory ignored completely
        check(MenuPolicy.evaluateClick(false, true, true, false, 10, 54, true, true) == ClickDecision.IGNORE,
                "normal chest click ignored");
        // Valid menu button click
        check(MenuPolicy.evaluateClick(true, true, true, false, 10, 54, true, true) == ClickDecision.EXECUTE,
                "valid menu click executes");
        // Shift-click / hotkey / swap-offhand / double-click (isLeftOrRight == false) -> CANCEL_ONLY
        check(MenuPolicy.evaluateClick(true, true, true, false, 10, 54, false, true) == ClickDecision.CANCEL_ONLY,
                "shift/hotkey/offhand/double click cancelled without execution");
        // Bottom player inventory click (rawSlot >= topSize) -> CANCEL_ONLY
        check(MenuPolicy.evaluateClick(true, true, true, false, 54, 54, true, true) == ClickDecision.CANCEL_ONLY,
                "bottom player inventory click cancelled");
        // Outside window click (rawSlot < 0) -> CANCEL_ONLY
        check(MenuPolicy.evaluateClick(true, true, true, false, -999, 54, true, true) == ClickDecision.CANCEL_ONLY,
                "outside click cancelled");
        // Border / decorative item (hasAction == false) -> CANCEL_ONLY
        check(MenuPolicy.evaluateClick(true, true, true, false, 0, 54, true, false) == ClickDecision.CANCEL_ONLY,
                "glass border click cancelled");
        // Busy lock (rapid double click) -> CANCEL_ONLY
        check(MenuPolicy.evaluateClick(true, true, true, true, 10, 54, true, true) == ClickDecision.CANCEL_ONLY,
                "busy lock blocks rapid re-click");
        // Non-owner click -> CANCEL_ONLY
        check(MenuPolicy.evaluateClick(true, true, false, false, 10, 54, true, true) == ClickDecision.CANCEL_ONLY,
                "non-owner click cancelled");
    }

    private static void testNavigationAndSubcommands() {
        check(MenuPolicy.parentOf(Page.CHAPTER) == Page.WORLD, "CHAPTER back -> WORLD");
        check(MenuPolicy.parentOf(Page.REGION_DETAIL) == Page.REGIONS, "REGION_DETAIL back -> REGIONS");
        check(MenuPolicy.parentOf(Page.REGIONS) == Page.HOME, "REGIONS back -> HOME");
        check(MenuPolicy.parentOf(Page.WEB) == Page.HOME, "WEB back -> HOME");
        check(MenuPolicy.parentOf(Page.ACTIVITY_DETAIL) == Page.ACTIVITIES, "ACTIVITY_DETAIL back -> ACTIVITIES");
        check(MenuPolicy.parentOf(Page.WORLD) == Page.HOME, "WORLD back -> HOME");
        check(MenuPolicy.parentOf(Page.TASKS) == Page.HOME, "TASKS back -> HOME");
        check(MenuPolicy.parentOf(Page.NOTICES) == Page.HOME, "NOTICES back -> HOME");
        check(MenuPolicy.parentOf(Page.TOOLS) == Page.HOME, "TOOLS back -> HOME");
        check(MenuPolicy.parentOf(Page.HONORS) == Page.HOME, "HONORS back -> HOME");
        check(MenuPolicy.parentOf(Page.CLAIM) == Page.HOME, "CLAIM back -> HOME");
        check(MenuPolicy.parentOf(Page.HOME) == Page.HOME, "HOME parent -> HOME");

        check(MenuPolicy.parseSubcommand("").orElseThrow() == Page.HOME, "/menu -> HOME");
        check(MenuPolicy.parseSubcommand("tasks").orElseThrow() == Page.TASKS, "/menu tasks -> TASKS");
        check(MenuPolicy.parseSubcommand("world").orElseThrow() == Page.WORLD, "/menu world -> WORLD");
        check(MenuPolicy.parseSubcommand("activities").orElseThrow() == Page.ACTIVITIES, "/menu activities -> ACTIVITIES");
        check(MenuPolicy.parseSubcommand("notices").orElseThrow() == Page.NOTICES, "/menu notices -> NOTICES");
        check(MenuPolicy.parseSubcommand("honors").orElseThrow() == Page.HONORS, "/menu honors -> HONORS");
        check(MenuPolicy.parseSubcommand("claim").orElseThrow() == Page.CLAIM, "/menu claim -> CLAIM");
        check(MenuPolicy.parseSubcommand("tools").orElseThrow() == Page.TOOLS, "/menu tools -> TOOLS");
        check(MenuPolicy.parseSubcommand("regions").orElseThrow() == Page.REGIONS, "/menu regions -> REGIONS");
        check(MenuPolicy.parseSubcommand("region").orElseThrow() == Page.REGIONS, "/menu region -> REGIONS");
        check(MenuPolicy.parseSubcommand("invalid").isEmpty(), "unknown subcommand rejected");
        check(MenuPolicy.menuTabCompletions("t").equals(List.of("tasks", "tools")), "tab completions filter");
        check(MenuPolicy.menuTabCompletions("r").equals(List.of("regions")), "tab completions regions");
    }

    private static void testProgressiveHomeLayout() {
        // Newcomer layout: Row 1 prioritizes basic entries (TASKS, WORLD, TECH, TOOLS)
        var newcomer = MenuPolicy.planHome(new FeatureFlags(true, true, true, true, true, false, 0));
        check(newcomer.get(10) == HomeEntry.TASKS, "newcomer Row 1 slot 10 = TASKS");
        check(newcomer.get(12) == HomeEntry.WORLD, "newcomer Row 1 slot 12 = WORLD");
        check(newcomer.get(14) == HomeEntry.TECH, "newcomer Row 1 slot 14 = TECH");
        check(newcomer.get(16) == HomeEntry.TOOLS, "newcomer Row 1 slot 16 = TOOLS");
        check(newcomer.get(29) == HomeEntry.NOTICES, "newcomer Row 3 slot 29 = NOTICES");
        check(newcomer.get(31) == HomeEntry.ACTIVITIES, "newcomer Row 3 slot 31 = ACTIVITIES");
        check(!newcomer.containsKey(33), "newcomer hides empty HONORS on Row 3 when no honors/claims");

        // Veteran / post-onboarding layout: all 7 sections cleanly arranged + CLAIM on 48
        var standard = MenuPolicy.planHome(new FeatureFlags(false, true, true, true, true, true, 2));
        check(standard.get(10) == HomeEntry.TASKS, "standard slot 10 = TASKS");
        check(standard.get(12) == HomeEntry.WORLD, "standard slot 12 = WORLD");
        check(standard.get(14) == HomeEntry.TECH, "standard slot 14 = TECH");
        check(standard.get(16) == HomeEntry.ACTIVITIES, "standard slot 16 = ACTIVITIES");
        check(standard.get(29) == HomeEntry.HONORS, "standard slot 29 = HONORS");
        check(standard.get(31) == HomeEntry.NOTICES, "standard slot 31 = NOTICES");
        check(standard.get(33) == HomeEntry.TOOLS, "standard slot 33 = TOOLS");
        check(standard.get(48) == HomeEntry.CLAIM, "standard slot 48 = CLAIM");
        check(!standard.containsKey(40), "regions disabled omits slot 40 (0.7.1 layout preserved)");

        // P1-B regions enabled adds slot 40 without shifting any 0.7.1 slot
        var withRegions = MenuPolicy.planHome(new FeatureFlags(false, true, true, true, true, true, 2, true));
        check(withRegions.get(40) == HomeEntry.REGIONS, "regions enabled places REGIONS at slot 40");
        check(withRegions.get(10) == HomeEntry.TASKS && withRegions.get(12) == HomeEntry.WORLD
                && withRegions.get(14) == HomeEntry.TECH && withRegions.get(16) == HomeEntry.ACTIVITIES
                && withRegions.get(29) == HomeEntry.HONORS && withRegions.get(31) == HomeEntry.NOTICES
                && withRegions.get(33) == HomeEntry.TOOLS && withRegions.get(48) == HomeEntry.CLAIM,
                "regions enabled preserves all 0.7.1 home slots unchanged");

        // Missing plugins naturally hide their buttons
        var missingSlimefunAndNotices = MenuPolicy.planHome(new FeatureFlags(false, true, false, false, false, false, 0));
        check(!missingSlimefunAndNotices.containsValue(HomeEntry.TECH), "missing Slimefun hides TECH");
        check(!missingSlimefunAndNotices.containsValue(HomeEntry.ACTIVITIES), "missing Activities/Intel hides ACTIVITIES");
        check(!missingSlimefunAndNotices.containsValue(HomeEntry.NOTICES), "missing NoticeFeed hides NOTICES");
        check(missingSlimefunAndNotices.containsValue(HomeEntry.WORLD), "WORLD stays visible");
        check(missingSlimefunAndNotices.containsValue(HomeEntry.TOOLS), "TOOLS stays visible");
    }

    private static void testNoticeFeedCacheAndValidation(Path dir) throws Exception {
        Path status = dir.resolve("status.json");
        Path changelog = dir.resolve("changelog.json");
        long[] now = {1_800_000_000L};

        String validStatus = """
                {
                  "checked_at": 1799999980,
                  "state": "online",
                  "announcement": {
                    "id": "20261225-menu",
                    "title": "幸存者手册上线",
                    "message": "输入 /menu 可统一查看任务、科技与公告。",
                    "published_at": 1799999000,
                    "expires_at": 1800000300,
                    "url": "/guide/changelog.html"
                  },
                  "maintenance_notice": {
                    "id": "m-1",
                    "phase": "countdown",
                    "message": "即将重启更新",
                    "deadline": 1800000120,
                    "expires_at": 1800000200
                  }
                }
                """;
        String validChangelog = """
                [
                  {"date":"2026-12-25","title":"公告与反馈","changes":["新增公开反馈"]},
                  {"date":"2026-12-24","title":"刷怪平衡","changes":["增加矿区喘息"]}
                ]
                """;
        Files.writeString(status, validStatus);
        Files.writeString(changelog, validChangelog);

        NoticeFeed feed = new NoticeFeed(status, changelog, () -> now[0]);
        var s1 = feed.snapshot(false);
        check(s1.statusFresh() && s1.announcement() != null && s1.maintenance() != null, "fresh status parsed");
        check(s1.changelog().size() == 2 && s1.changelog().getFirst().title().equals("公告与反馈"), "changelog parsed");
        check(feed.statusDiskReads == 1 && feed.changelogDiskReads == 1, "initial read hits disk once");

        // Second call within TTL -> zero extra disk reads
        now[0] += 5;
        var s2 = feed.snapshot(false);
        check(s2.announcement() != null && feed.statusDiskReads == 1 && feed.changelogDiskReads == 1, "TTL cache skips disk");

        // Force refresh with unchanged file -> checks mtime, skips file read!
        var s3 = feed.snapshot(true);
        check(s3.announcement() != null && feed.statusDiskReads == 1 && feed.changelogDiskReads == 1, "mtime check skips unchanged read");

        // Past maintenance & status freshness (>150s stale) -> expires dynamically even before disk change!
        now[0] = 1_800_000_200L;
        var s4 = feed.snapshot(false);
        check(!s4.statusFresh() && s4.announcement() == null && s4.maintenance() == null, "stale snapshot drops notices automatically");

        // Malicious external URL in announcement rejected
        String badUrlStatus = """
                {
                  "checked_at": 1800000190,
                  "state": "online",
                  "announcement": {
                    "id": "bad-url",
                    "title": "Bad",
                    "message": "Phishing",
                    "published_at": 1800000000,
                    "expires_at": 1800000900,
                    "url": "https://evil.example/steal"
                  }
                }
                """;
        Files.writeString(status, badUrlStatus);
        Files.setLastModifiedTime(status, FileTime.fromMillis(System.currentTimeMillis() + 5000));
        var s5 = feed.snapshot(true);
        check(s5.statusFresh() && s5.announcement() == null && feed.statusDiskReads == 2, "disallowed URL rejected on refresh");

        // Corrupt JSON degrades safely without throwing
        Files.writeString(status, "{not-json");
        Files.setLastModifiedTime(status, FileTime.fromMillis(System.currentTimeMillis() + 10000));
        var s6 = feed.snapshot(true);
        check(!s6.statusFresh() && s6.announcement() == null, "corrupt status degrades cleanly");
    }

    private static void testCampaignFingerprintUnchanged(Path campaignTsv) throws Exception {
        CampaignPlan plan = CampaignPlan.read(Files.newInputStream(campaignTsv));
        check("ec062f7b-c640-3bfe-a8c0-1c28cc937a3d".equals(plan.fingerprint),
                "campaign.tsv fingerprint matches live 0.6.2 baseline");
    }
}
