package io.wasteland.progression;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Persistent dedupe helper for first-success short hints. Only own plugin data file is
 * touched (never player inventory/player data files), and reminders are emitted only
 * from explicit success call sites, never on join/broadcast.
 */
final class FirstEntryHint {
    enum Kind {
        REWARD_COUPON,
        LAND_CLAIM,
        QUEST_COMPLETE, FIRST_JOIN, NICKNAME, TECH_GUIDE, MEDICAL, FIRST_DAILY
    }

    private final Path file;
    private final Set<String> fired = new HashSet<>();

    FirstEntryHint() {
        this.file = null;
    }

    FirstEntryHint(Path file) {
        this.file = file;
        if (file != null && Files.isRegularFile(file)) {
            try {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    String s = line.strip();
                    if (s.startsWith("fired=") && s.length() > 6) fired.add(s.substring(6));
                }
            } catch (IOException | RuntimeException ignored) {
            }
        }
    }

    synchronized boolean claimOnce(UUID playerId, Kind kind, long nowMs, boolean successPath) {
        if (!successPath || playerId == null || kind == null) return false;
        String key = kind.name() + "|" + playerId;
        if (!fired.add(key)) return false;
        if (file != null) {
            try {
                if (file.getParent() != null) Files.createDirectories(file.getParent());
                Files.writeString(file, "fired=" + key + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
            }
        }
        return true;
    }

    synchronized boolean seen(UUID id,Kind kind){return id!=null&&kind!=null&&fired.contains(kind.name()+"|"+id);}
    static String textOf(Kind kind) {
        return switch (kind) {
            case REWARD_COUPON -> "首次奖励已到账：可到 /menu rewards 查看，或输入 /cmd 查询用法。";
            case LAND_CLAIM -> "首次领地提示：/menu 查看快捷入口，领地操作仍走 /claim 原生指令。";
            case QUEST_COMPLETE -> "首次任务完成：/menu 查看下一页入口，/cmd 查询指令用法。";
            case FIRST_JOIN -> "联络员：从当前行动开始。";
            case NICKNAME -> "设置好友容易辨认的昵称：/nick <昵称>。";
            case TECH_GUIDE -> "使用 /menu tech 查看科技或机械配方，/sfzh 中文搜索。";
            case MEDICAL -> "战地医疗任务与药剂可从 /menu tasks 查看。";
            case FIRST_DAILY -> "每天委托轮换，使用 /menu today 查看。";
        };
    }

    String peek(Kind kind) {
        return textOf(kind);
    }
}
