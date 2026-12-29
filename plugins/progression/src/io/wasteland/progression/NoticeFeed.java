package io.wasteland.progression;

import com.google.gson.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.LongSupplier;

final class NoticeFeed {
    private static final String HOST = MenuPolicy.GUIDE_HOST;
    private static final Set<String> LINKS = Set.of("/guide/changelog.html", "/guide-zh.html", "/guide/commands.html", "/guide/play.html");
    private static final long MAX_STATUS_BYTES = 8192L;
    private static final long MAX_CHANGELOG_BYTES = 32768L;
    static final long CACHE_TTL_SECONDS = 10L;

    record AnnouncementView(String id, String title, String message, String url, long publishedAt, long expiresAt) {}
    record MaintenanceView(String id, String phase, String message, long deadline, long expiresAt) {}
    record ChangelogItem(String date, String title, List<String> changes) {}
    record Snapshot(
            long checkedAt,
            String serverState,
            boolean statusFresh,
            AnnouncementView announcement,
            MaintenanceView maintenance,
            List<ChangelogItem> changelog) {
        boolean hasActiveAlert() { return announcement != null || maintenance != null; }
    }

    private record ParsedStatus(long checkedAt, String serverState, AnnouncementView announcement, MaintenanceView maintenance) {}

    private final NamespacedKey seen, maintenanceSeen;
    private final Path file;
    private final Path changelogFile;
    private final LongSupplier clock;

    private long lastCheckAt = Long.MIN_VALUE;
    private long statusMtime = Long.MIN_VALUE, statusSize = -1L;
    private long changelogMtime = Long.MIN_VALUE, changelogSize = -1L;
    private ParsedStatus cachedStatus;
    private List<ChangelogItem> cachedChangelog = List.of();
    int statusDiskReads;
    int changelogDiskReads;

    NoticeFeed(WastelandProgression plugin) {
        this.seen = new NamespacedKey(plugin, "announcement_seen");
        this.maintenanceSeen = new NamespacedKey(plugin, "maintenance_seen");
        Path gameRoot = plugin.getDataFolder().toPath().toAbsolutePath().normalize().getParent().getParent();
        this.file = gameRoot.resolve("guide/public/guide/status.json");
        this.changelogFile = gameRoot.resolve("guide/content/changelog.json");
        this.clock = () -> Instant.now().getEpochSecond();
    }

    /** Pure-Java constructor for standalone unit tests (no Bukkit runtime needed). */
    NoticeFeed(Path statusFile, Path changelogFile, LongSupplier clockSeconds) {
        this.seen = null;
        this.maintenanceSeen = null;
        this.file = Objects.requireNonNull(statusFile);
        this.changelogFile = changelogFile;
        this.clock = Objects.requireNonNull(clockSeconds);
    }

    static boolean cue(long now, long updated, long expires) {
        return updated > 0 && now - updated <= 150 && updated - now <= 60 && expires > now;
    }

    static boolean id(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,79}");
    }

    static boolean text(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max
                && value.codePoints().noneMatch(c -> c < 32 || (c >= 127 && c <= 159) || c == 167);
    }

    private static String str(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonPrimitive()) return null;
        return obj.get(key).getAsString();
    }

    private static long num(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonPrimitive()) return 0L;
        try { return obj.get(key).getAsLong(); }
        catch (NumberFormatException ex) { return 0L; }
    }

    private static JsonObject obj(JsonObject root, String key) {
        if (root == null || !root.has(key) || !root.get(key).isJsonObject()) return null;
        return root.getAsJsonObject(key);
    }

    private void refreshCache(long now, boolean forceRefresh) {
        if (!forceRefresh && lastCheckAt != Long.MIN_VALUE && now >= lastCheckAt && now - lastCheckAt < CACHE_TTL_SECONDS) {
            return;
        }
        lastCheckAt = now;
        refreshStatus();
        refreshChangelog();
    }

    private void refreshStatus() {
        try {
            if (file == null || Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
                cachedStatus = null;
                statusMtime = Long.MIN_VALUE;
                statusSize = -1L;
                return;
            }
            long size = Files.size(file);
            if (size <= 0 || size > MAX_STATUS_BYTES) {
                cachedStatus = null;
                return;
            }
            long mtime = Files.getLastModifiedTime(file).toMillis();
            if (mtime == statusMtime && size == statusSize) return;

            String raw = Files.readString(file, StandardCharsets.UTF_8);
            statusDiskReads++;
            statusMtime = mtime;
            statusSize = size;
            cachedStatus = parseStatus(raw);
        } catch (Exception ignored) {
            cachedStatus = null;
        }
    }

    private static ParsedStatus parseStatus(String raw) {
        JsonElement el = JsonParser.parseString(raw);
        if (!el.isJsonObject()) return null;
        JsonObject root = el.getAsJsonObject();
        long checkedAt = num(root, "checked_at");
        String state = str(root, "state");

        AnnouncementView ann = null;
        JsonObject a = obj(root, "announcement");
        if (a != null) {
            String key = str(a, "id"), title = str(a, "title"), message = str(a, "message"), url = str(a, "url");
            long pub = num(a, "published_at"), exp = num(a, "expires_at");
            if (id(key) && text(title, 40) && text(message, 180) && url != null && (LINKS.contains(url) || MenuPolicy.AllowedUrl.byPath(url).isPresent())) {
                ann = new AnnouncementView(key, title, message, url, pub, exp);
            }
        }

        MaintenanceView maint = null;
        JsonObject m = obj(root, "maintenance_notice");
        if (m != null) {
            String key = str(m, "id"), phase = str(m, "phase"), message = str(m, "message");
            long deadline = num(m, "deadline"), exp = num(m, "expires_at");
            if (id(key) && phase != null && Set.of("countdown", "restarting", "restored").contains(phase) && text(message, 120)) {
                maint = new MaintenanceView(key, phase, message, deadline, exp);
            }
        }
        return new ParsedStatus(checkedAt, state == null ? "" : state, ann, maint);
    }

    private void refreshChangelog() {
        try {
            if (changelogFile == null || Files.isSymbolicLink(changelogFile) || !Files.isRegularFile(changelogFile)) {
                cachedChangelog = List.of();
                changelogMtime = Long.MIN_VALUE;
                changelogSize = -1L;
                return;
            }
            long size = Files.size(changelogFile);
            if (size <= 0 || size > MAX_CHANGELOG_BYTES) {
                cachedChangelog = List.of();
                return;
            }
            long mtime = Files.getLastModifiedTime(changelogFile).toMillis();
            if (mtime == changelogMtime && size == changelogSize) return;

            String raw = Files.readString(changelogFile, StandardCharsets.UTF_8);
            changelogDiskReads++;
            changelogMtime = mtime;
            changelogSize = size;
            cachedChangelog = parseChangelog(raw);
        } catch (Exception ignored) {
            cachedChangelog = List.of();
        }
    }

    private static List<ChangelogItem> parseChangelog(String raw) {
        JsonElement el = JsonParser.parseString(raw);
        if (!el.isJsonArray()) return List.of();
        List<ChangelogItem> out = new ArrayList<>();
        for (JsonElement item : el.getAsJsonArray()) {
            if (out.size() >= 5) break;
            if (!item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            String date = str(o, "date"), title = str(o, "title");
            if (!text(date, 20) || !text(title, 40)) continue;
            List<String> changes = new ArrayList<>();
            if (o.has("changes") && o.get("changes").isJsonArray()) {
                for (JsonElement c : o.getAsJsonArray("changes")) {
                    if (changes.size() >= 4) break;
                    if (c.isJsonPrimitive()) {
                        String line = c.getAsString();
                        if (text(line, 120)) changes.add(line);
                    }
                }
            }
            out.add(new ChangelogItem(date, title, List.copyOf(changes)));
        }
        return List.copyOf(out);
    }

    Snapshot snapshot(boolean forceRefresh) {
        long now = clock.getAsLong();
        refreshCache(now, forceRefresh);
        ParsedStatus st = cachedStatus;
        if (st == null) {
            return new Snapshot(0L, "", false, null, null, cachedChangelog);
        }
        boolean fresh = st.checkedAt > 0 && now - st.checkedAt <= 150 && st.checkedAt - now <= 60;
        AnnouncementView activeAnn = null;
        if (st.announcement != null && cue(now, st.checkedAt, st.announcement.expiresAt()) && st.announcement.publishedAt() <= now) {
            activeAnn = st.announcement;
        }
        MaintenanceView activeMaint = null;
        if (st.maintenance != null && cue(now, st.checkedAt, st.maintenance.expiresAt())) {
            activeMaint = st.maintenance;
        }
        return new Snapshot(st.checkedAt, st.serverState, fresh, activeAnn, activeMaint, cachedChangelog);
    }

    long nowSeconds() { return clock.getAsLong(); }

    void send(Player p) {
        if (seen == null || maintenanceSeen == null) return;
        try {
            long now = clock.getAsLong();
            Snapshot snap = snapshot(false);
            var data = p.getPersistentDataContainer();
            AnnouncementView a = snap.announcement();
            if (a != null && LINKS.contains(a.url()) && !a.id().equals(data.get(seen, PersistentDataType.STRING))) {
                p.sendMessage(Component.text("【公告】" + a.title() + "：" + a.message() + " ")
                        .append(Component.text("[查看详情]").clickEvent(ClickEvent.openUrl(HOST + a.url()))));
                data.set(seen, PersistentDataType.STRING, a.id());
            }
            MaintenanceView m = snap.maintenance();
            if (m == null) return;
            if (m.phase().equals("countdown") || m.phase().equals("restarting")) {
                long left = m.deadline() - now;
                String state = m.phase().equals("countdown") && left > 0 ? "预计 " + left + " 秒后维护" : "服务器即将维护";
                p.sendMessage(Component.text("【维护】" + state + "：" + m.message()));
            } else if (m.phase().equals("restored") && "online".equals(snap.serverState())
                    && !m.id().equals(data.get(maintenanceSeen, PersistentDataType.STRING))) {
                p.sendMessage(Component.text("【维护】服务器已恢复，可以继续游玩。"));
                data.set(maintenanceSeen, PersistentDataType.STRING, m.id());
            }
        } catch (Exception ignored) {
            /* invalid/stale public snapshot never interferes with player login */
        }
    }
}
