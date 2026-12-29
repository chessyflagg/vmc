package io.wasteland.progression.later;

import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Shared pure policy for the two newly added native proof adapters (C10 NETWORK_IO_BATCH_PROOF and
 * C13 ENERGY_GRID_LOAD_PROOF). It holds only the single shared bounded window / registration /
 * receipt-slot rules; it never touches Bukkit, the ledger, inventories or the network.
 *
 * <p>C10 accepts only the real native positive STICK output action for the exact crafter accessor with the
 * exact 2 OAK_PLANKS consumed / 4 STICK produced complete stable batch, unchanged blueprint and an
 * undisturbed bounded window. The native negative OAK_PLANKS record is deliberately NOT consulted (it was
 * always 0 in the 73 probe). C13 accepts only a loaded coalfire+solar+regulator grid without precharge or
 * external generation and six consecutive real consumer completions each showing a readable negative
 * registered energy-state delta; daylight, rated output and inventory are never counted.
 */
public final class LaterNativeProofPolicy {
    private LaterNativeProofPolicy() {}

    public static final String EVENT_SOURCE_NETWORK_IO = "NetworksItemFlowViewerAutoCrafterPositiveBatchV1";

    public static final String C10_INPUT_ITEM = "OAK_PLANKS";
    public static final int C10_INPUT_PER_BATCH = 2;
    public static final String C10_OUTPUT_ITEM = "STICK";
    public static final int C10_OUTPUT_PER_BATCH = 4;
    public static final int MAX_NETWORK_BATCHES = 4;

    public static final String C13_CONSUMER_ID = "ELECTRIC_FURNACE";
    public static final int C13_REQUIRED_SEGMENTS = 6;
    public static final int C13_MAX_CAPACITORS = 4;

    public static final String ROLE_CONTROLLER = "CONTROLLER";
    public static final String ROLE_AUTO_CRAFTER = "AUTO_CRAFTER";
    public static final String ROLE_CELL = "CELL";
    public static final String ROLE_VIEWER = "VIEWER";
    public static final String ROLE_COAL_GENERATOR = "COAL_GENERATOR";
    public static final String ROLE_SOLAR_GENERATOR = "SOLAR_GENERATOR";
    public static final String ROLE_ENERGY_REGULATOR = "ENERGY_REGULATOR";
    public static final String ROLE_CONSUMER = "CONSUMER";
    public static final String ROLE_CAPACITOR = "CAPACITOR";
    public static final String ITEM_CONTROLLER = "NTW_CONTROLLER";
    public static final String ITEM_AUTO_CRAFTER = "NTW_AUTO_CRAFTER";
    public static final String ITEM_CELL = "NTW_CELL";
    public static final String ITEM_VIEWER = "NTW_EXPANSION_ITEM_FLOW_VIEWER";
    public static final String ITEM_COAL_GENERATOR = "COAL_GENERATOR";
    public static final String ITEM_SOLAR_GENERATOR = "SOLAR_GENERATOR";
    public static final String ITEM_ENERGY_REGULATOR = "ENERGY_REGULATOR";
    public static final String ITEM_CAPACITOR = "NTW_CAPACITOR_1";

    public static final int MAX_COMPONENTS = 8;
    public static final int MAX_COORD = 30_000_000;
    public static final int MAX_RECORD_ROWS = 128;

    public static final long NETWORK_WINDOW_TTL_MS = 60_000L;
    public static final long GRID_WINDOW_TTL_MS = 120_000L;
    public static final long MIN_SCAN_INTERVAL_MS = 500L;
    public static final long SCAN_PERIOD_MS = 1_000L;
    public static final int NETWORK_MAX_SCANS = 90;
    public static final int GRID_MAX_SCANS = 120;
    public static final int C13_MAX_LOAD_TICKS = (int) (GRID_WINDOW_TTL_MS / 50L);
    public static final int MAX_CLOCK_SKEW_MS = 2_000;

    public enum NativeKind { NETWORK_IO_BATCH, ENERGY_GRID_LOAD }

    public record NativeComponent(String role, String slimefunId, int x, int y, int z) {
        public NativeComponent {
            role = normalize(role);
            slimefunId = normalize(slimefunId);
        }
    }

    public record NativeRegistration(
            NativeKind kind, String goalId, String worldName, String siteRefId, UUID ownerRep,
            List<NativeComponent> components) {
        public NativeRegistration {
            goalId = trim(goalId);
            worldName = trim(worldName);
            siteRefId = trim(siteRefId);
            components = components == null ? List.of() : List.copyOf(components);
        }

        public NativeComponent component(String role) {
            for (NativeComponent c : components) if (c != null && c.role().equals(role)) return c;
            return null;
        }
    }

    public record Decision(boolean allowed, String code, String message) {
        public static Decision allow() { return new Decision(true, "OK", ""); }
        public static Decision deny(String code, String message) {
            return new Decision(false, trim(code), trim(message));
        }
    }

    public static Decision validateRegistration(NativeRegistration r) {
        return validateRegistration(r, false);
    }

    /** Fixed equipment template; owner is supplied by a real onsite start, never guessed. */
    public static Decision validateTemplate(NativeRegistration r) {
        return validateRegistration(r, true);
    }

    private static Decision validateRegistration(NativeRegistration r, boolean template) {
        if (r == null || r.kind() == null) return Decision.deny("INVALID_REGISTRATION", "缺少原生窗口注册。");
        if (!validId(r.goalId(), 64) || r.worldName().isEmpty() || r.worldName().length() > 64
                || !validToken(r.siteRefId(), 128) || (!template && r.ownerRep() == null)) {
            return Decision.deny("INVALID_REGISTRATION", "原生窗口注册字段不完整。");
        }
        if (r.components().isEmpty() || r.components().size() > MAX_COMPONENTS) {
            return Decision.deny("INVALID_REGISTRATION", "注册组件数量越界。");
        }
        Set<String> positions = new HashSet<>();
        Set<String> roles = new HashSet<>();
        TreeMap<String, Integer> counts = new TreeMap<>();
        for (NativeComponent c : r.components()) {
            if (c == null || !validId(c.role(), 32) || !validId(c.slimefunId(), 96)
                    || Math.abs((long) c.x()) > MAX_COORD || Math.abs((long) c.y()) > MAX_COORD
                    || Math.abs((long) c.z()) > MAX_COORD) {
                return Decision.deny("INVALID_REGISTRATION", "注册组件字段无效。");
            }
            if (!positions.add(c.x() + ":" + c.y() + ":" + c.z())) {
                return Decision.deny("INVALID_REGISTRATION", "注册组件位置重复。");
            }
            counts.merge(c.role(), 1, Integer::sum);
        }
        if (r.kind() == NativeKind.NETWORK_IO_BATCH) {
            roles.add(ROLE_CONTROLLER);
            roles.add(ROLE_AUTO_CRAFTER);
            roles.add(ROLE_CELL);
            roles.add(ROLE_VIEWER);
            if (r.components().size() != 4 || !counts.keySet().equals(roles)
                    || !exactRole(r, ROLE_CONTROLLER, ITEM_CONTROLLER)
                    || !exactRole(r, ROLE_AUTO_CRAFTER, ITEM_AUTO_CRAFTER)
                    || !exactRole(r, ROLE_CELL, ITEM_CELL)
                    || !exactRole(r, ROLE_VIEWER, ITEM_VIEWER)) {
                return Decision.deny("INVALID_REGISTRATION", "C10 注册必须恰好为 controller/crafter/cell/viewer 四个固定原生组件。");
            }
            return Decision.allow();
        }
        roles.add(ROLE_COAL_GENERATOR);
        roles.add(ROLE_SOLAR_GENERATOR);
        roles.add(ROLE_ENERGY_REGULATOR);
        roles.add(ROLE_CONSUMER);
        roles.add(ROLE_CAPACITOR);
        if (!counts.keySet().equals(roles)
                || !exactRole(r, ROLE_COAL_GENERATOR, ITEM_COAL_GENERATOR)
                || !exactRole(r, ROLE_SOLAR_GENERATOR, ITEM_SOLAR_GENERATOR)
                || !exactRole(r, ROLE_ENERGY_REGULATOR, ITEM_ENERGY_REGULATOR)
                || !exactRole(r, ROLE_CONSUMER, C13_CONSUMER_ID)) {
            return Decision.deny("INVALID_REGISTRATION", "C13 注册必须包含煤/光伏/调节器/合法耗能消费者固定组件且无未登记角色。");
        }
        int caps = counts.getOrDefault(ROLE_CAPACITOR, 0);
        if (caps < 1 || caps > C13_MAX_CAPACITORS) {
            return Decision.deny("INVALID_REGISTRATION", "C13 需注册 1..4 个已观测原生储能电容。");
        }
        for (NativeComponent c : r.components()) {
            if (ROLE_CAPACITOR.equals(c.role()) && !ITEM_CAPACITOR.equals(c.slimefunId())) {
                return Decision.deny("INVALID_REGISTRATION", "C13 电容必须为 73 已观测的 NTW_CAPACITOR_1。");
            }
        }
        return Decision.allow();
    }

    private static boolean exactRole(NativeRegistration r, String role, String itemId) {
        int n = 0;
        for (NativeComponent c : r.components()) {
            if (!role.equals(c.role())) continue;
            if (!itemId.equals(c.slimefunId())) return false;
            n++;
        }
        return n == 1;
    }

    public static int maxUnits(NativeKind kind) {
        return kind == NativeKind.NETWORK_IO_BATCH ? MAX_NETWORK_BATCHES : C13_REQUIRED_SEGMENTS;
    }

    public static long ttlFor(NativeKind kind) {
        return kind == NativeKind.NETWORK_IO_BATCH ? NETWORK_WINDOW_TTL_MS : GRID_WINDOW_TTL_MS;
    }

    public static int maxScansFor(NativeKind kind) {
        return kind == NativeKind.NETWORK_IO_BATCH ? NETWORK_MAX_SCANS : GRID_MAX_SCANS;
    }

    public static boolean validUnits(NativeKind kind, int units) {
        return units >= 1 && units <= maxUnits(kind);
    }

    public static boolean withinWindow(long startMs, long nowMs, long ttlMs) {
        return startMs > 0L && nowMs >= startMs && nowMs - startMs <= ttlMs;
    }

    public static boolean scanIntervalOk(long lastScanMs, long nowMs) {
        return lastScanMs <= 0L || (nowMs >= lastScanMs && nowMs - lastScanMs >= MIN_SCAN_INTERVAL_MS);
    }

    public static List<RecipeItem> networkConsumed(int batches) {
        if (batches < 1 || batches > MAX_NETWORK_BATCHES) return List.of();
        return List.of(new RecipeItem(C10_INPUT_ITEM, batches * C10_INPUT_PER_BATCH));
    }

    public static List<RecipeItem> networkProduced(int batches) {
        if (batches < 1 || batches > MAX_NETWORK_BATCHES) return List.of();
        return List.of(new RecipeItem(C10_OUTPUT_ITEM, batches * C10_OUTPUT_PER_BATCH));
    }

    public static boolean matchesNetworkItems(List<RecipeItem> consumed, List<RecipeItem> produced, int batches) {
        if (batches < 1 || batches > MAX_NETWORK_BATCHES) return false;
        return networkConsumed(batches).equals(consumed) && networkProduced(batches).equals(produced);
    }

    public static List<String> gridMachines() {
        return List.of(C13_CONSUMER_ID);
    }

    public static boolean validGridMachines(List<String> machines) {
        if (machines == null || machines.isEmpty() || machines.size() > 8) return false;
        Set<String> seen = new HashSet<>();
        for (String m : machines) {
            if (m == null || !validId(m, 96) || !seen.add(m.toUpperCase(Locale.ROOT))) return false;
        }
        return true;
    }

    public static boolean matchesGridMachines(List<String> machines) {
        return gridMachines().equals(machines);
    }

    public static boolean validLoadTicks(int ticks) {
        return ticks >= 1 && ticks <= C13_MAX_LOAD_TICKS;
    }

    public static boolean validWindowToken(String token) {
        return validToken(token, 64);
    }

    public static boolean validGridId(String gridId) {
        return validToken(gridId, 64);
    }

    public static boolean validId(String value, int maxLength) {
        if (value == null) return false;
        String raw = value.trim();
        return !raw.isEmpty() && raw.length() <= maxLength && raw.matches("[A-Za-z0-9_]+");
    }

    public static boolean validToken(String value, int maxLength) {
        if (value == null) return false;
        String raw = value.trim();
        return !raw.isEmpty() && raw.length() <= maxLength && raw.matches("[A-Za-z0-9_.:-]+");
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
