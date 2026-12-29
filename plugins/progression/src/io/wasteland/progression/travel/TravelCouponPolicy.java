package io.wasteland.progression.travel;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-Java safety policy for coordinate / public-route coupon landing validation (P3-120).
 * Bukkit-specific probes live in {@link NativeTravelCouponService}; this class is testable without
 * a server and never loads chunks or mutates any world/ledger.
 */
public final class TravelCouponPolicy {
    public static final int WARMUP_TICKS = 200; // 10 seconds at 20 TPS
    public static final int MAX_COORD = 30_000_000;

    private TravelCouponPolicy() {}

    public record Target(int x, int y, int z) {}

    public enum Denial {
        OK,
        BAD_COORDINATES,
        WORLD_UNAVAILABLE,
        WRONG_DIMENSION,
        OUT_OF_HEIGHT,
        WORLD_BORDER,
        CHUNK_NOT_LOADED,
        CHUNK_NOT_GENERATED,
        LAND_API_UNAVAILABLE,
        PRIVATE_CLAIM,
        REGION_SERVICE_UNAVAILABLE,
        PROTECTED_AREA,
        LOCKED_PUBLIC_REGION,
        REGION_WAITING_UNLOADED,
        NO_SAFE_SUPPORT,
        FEET_NOT_AIR,
        HEAD_NOT_AIR,
        HAZARD_BLOCK,
        ROUTE_UNKNOWN,
        ROUTE_NOT_OPEN,
        ROUTE_NOT_VISITED,
        ROUTE_INVALID,
        INACTIVE
    }

    public enum BlockClass {
        AIR_LIKE,
        SAFE_SUPPORT,
        HAZARD_WATER,
        HAZARD_LAVA,
        HAZARD_FIRE,
        HAZARD_OTHER,
        SOLID_BLOCKED
    }

    public enum ClaimDecision { ALLOWED, PRIVATE_DENIED, API_UNAVAILABLE }

    public enum RegionDecision { ALLOWED, LOCKED, PROTECTED, UNAVAILABLE, WAITING_UNLOADED }

    public interface WorldProbe {
        int minHeight();
        int maxHeight();
        boolean chunkLoaded(int chunkX, int chunkZ);
        boolean chunkGenerated(int chunkX, int chunkZ);
        boolean insideWorldBorder(int x, int y, int z);
        BlockClass blockAt(int x, int y, int z);
    }

    public record Verdict(Denial denial, String detailZh) {
        public Verdict { Objects.requireNonNull(denial, "denial"); detailZh = detailZh == null ? "" : detailZh; }
        public boolean ok() { return denial == Denial.OK; }
    }

    /** Strict integer coordinate parser; rejects decimals, whitespace/format tricks, and overflow. */
    public static Integer parseCoordinate(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (!s.matches("[+-]?[0-9]{1,9}")) return null;
        long v;
        try {
            v = Long.parseLong(s);
        } catch (NumberFormatException ex) {
            return null;
        }
        if (v < -MAX_COORD || v > MAX_COORD) return null;
        return (int) v;
    }

    public static Target parseTarget(String xs, String ys, String zs) {
        Integer x = parseCoordinate(xs);
        Integer y = parseCoordinate(ys);
        Integer z = parseCoordinate(zs);
        if (x == null || y == null || z == null) return null;
        return new Target(x, y, z);
    }

    public static Verdict validate(Target t, WorldProbe world, ClaimDecision claim, RegionDecision region) {
        if (t == null) return new Verdict(Denial.BAD_COORDINATES, "坐标格式无效（仅支持整数 X Y Z）。");
        if (world == null) return new Verdict(Denial.WORLD_UNAVAILABLE, "目标世界不可用。");
        if (claim == null) claim = ClaimDecision.API_UNAVAILABLE;
        if (region == null) region = RegionDecision.UNAVAILABLE;

        int minY = world.minHeight();
        int maxY = world.maxHeight();
        if (t.y() <= minY || (long) t.y() + 1L >= maxY) {
            return new Verdict(Denial.OUT_OF_HEIGHT, "目标高度超出世界范围。");
        }
        if (!world.insideWorldBorder(t.x(), t.y(), t.z())) {
            return new Verdict(Denial.WORLD_BORDER, "目标位于世界边界之外。");
        }
        int cx = t.x() >> 4;
        int cz = t.z() >> 4;
        if (!world.chunkLoaded(cx, cz)) {
            return new Verdict(Denial.CHUNK_NOT_LOADED, "目标区块尚未加载（不会强制加载新区块）。");
        }
        if (!world.chunkGenerated(cx, cz)) {
            return new Verdict(Denial.CHUNK_NOT_GENERATED, "目标区块尚未生成。");
        }
        if (claim == ClaimDecision.API_UNAVAILABLE) {
            return new Verdict(Denial.LAND_API_UNAVAILABLE, "领地接口不可用，无法确认是否禁止访问。");
        }
        if (claim == ClaimDecision.PRIVATE_DENIED) {
            return new Verdict(Denial.PRIVATE_CLAIM, "目标位于他人禁止访问的私人领地。");
        }
        switch (region) {
            case UNAVAILABLE -> { return new Verdict(Denial.REGION_SERVICE_UNAVAILABLE, "公共区域接口不可用，无法确认开放状态。"); }
            case PROTECTED -> { return new Verdict(Denial.PROTECTED_AREA, "目标属于受保护区域/设施核心，禁止快捷传送。"); }
            case LOCKED -> { return new Verdict(Denial.LOCKED_PUBLIC_REGION, detailZh(Denial.LOCKED_PUBLIC_REGION)); }
            case WAITING_UNLOADED -> { return new Verdict(Denial.REGION_WAITING_UNLOADED, detailZh(Denial.REGION_WAITING_UNLOADED)); }
            case ALLOWED -> { /* continue */ }
        }

        BlockClass support = world.blockAt(t.x(), t.y() - 1, t.z());
        if (support != BlockClass.SAFE_SUPPORT) {
            return new Verdict(Denial.NO_SAFE_SUPPORT, "目标脚下没有安全的可站立实体方块。");
        }
        BlockClass feet = world.blockAt(t.x(), t.y(), t.z());
        if (isHazard(feet)) return new Verdict(Denial.HAZARD_BLOCK, "目标位置存在水、岩浆或危险方块。");
        if (feet != BlockClass.AIR_LIKE) return new Verdict(Denial.FEET_NOT_AIR, "目标脚部空间被占用。");
        BlockClass head = world.blockAt(t.x(), t.y() + 1, t.z());
        if (isHazard(head)) return new Verdict(Denial.HAZARD_BLOCK, "目标头部位置存在水、岩浆或危险方块。");
        if (head != BlockClass.AIR_LIKE) return new Verdict(Denial.HEAD_NOT_AIR, "目标头部空间被占用。");

        // Reject adjacent hazard liquids/fire around the two-block standing space (water/lava danger).
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nearX=(t.x()+dx)>>4,nearZ=(t.z()+dz)>>4;
                if(!world.chunkLoaded(nearX,nearZ))return new Verdict(Denial.CHUNK_NOT_LOADED,detailZh(Denial.CHUNK_NOT_LOADED));
                if(!world.chunkGenerated(nearX,nearZ))return new Verdict(Denial.CHUNK_NOT_GENERATED,detailZh(Denial.CHUNK_NOT_GENERATED));
                for (int dy = 0; dy <= 1; dy++) {
                    BlockClass around = world.blockAt(t.x() + dx, t.y() + dy, t.z() + dz);
                    if (isHazard(around)) {
                        return new Verdict(Denial.HAZARD_BLOCK, "目标附近存在水、岩浆或危险方块。");
                    }
                }
            }
        }
        return new Verdict(Denial.OK, "安全落地校验通过。");
    }

    /**
     * Chunks covered by {@link #validate} for a target: the target chunk plus every chunk touched
     * by the 3x3 block hazard neighbourhood. Pure helper so callers only request existing generated
     * chunks for validation and never probe unloaded blocks synchronously.
     */
    public static List<ChunkLoadCoordinator.ChunkKey> validationChunks(String world, Target t) {
        if (world == null || t == null) return List.of();
        Set<ChunkLoadCoordinator.ChunkKey> out = new LinkedHashSet<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                out.add(new ChunkLoadCoordinator.ChunkKey(world, (t.x() + dx) >> 4, (t.z() + dz) >> 4));
            }
        }
        return new ArrayList<>(out);
    }

    public static boolean isHazard(BlockClass b) {
        return b == BlockClass.HAZARD_WATER || b == BlockClass.HAZARD_LAVA
                || b == BlockClass.HAZARD_FIRE || b == BlockClass.HAZARD_OTHER;
    }

    public static String detailZh(Denial d) {
        if (d == null) return "未知原因";
        return switch (d) {
            case OK -> "通过";
            case BAD_COORDINATES -> "坐标格式无效（仅支持整数 X Y Z）。";
            case WORLD_UNAVAILABLE -> "目标世界不可用。";
            case WRONG_DIMENSION -> "仅允许主世界同维度传送。";
            case OUT_OF_HEIGHT -> "目标高度超出世界范围。";
            case WORLD_BORDER -> "目标位于世界边界之外。";
            case CHUNK_NOT_LOADED -> "目标区块尚未加载（不会同步生成；将按需异步加载已生成的区块并重新校验）。";
            case CHUNK_NOT_GENERATED -> "目标区块尚未生成（不会生成新区块）。";
            case LAND_API_UNAVAILABLE -> "领地接口不可用，无法确认是否禁止访问。";
            case PRIVATE_CLAIM -> "目标位于他人禁止访问的私人领地。";
            case REGION_SERVICE_UNAVAILABLE -> "公共区域接口不可用，无法确认开放状态。";
            case PROTECTED_AREA -> "目标属于受保护区域/设施核心，禁止快捷传送。";
            case LOCKED_PUBLIC_REGION -> "目标属于未开放、未恢复、已暂停、状态切换中或核实异常的公共区域。";
            case REGION_WAITING_UNLOADED -> "目标区域正在等待区块加载核实（将按需加载已生成的核实区块后重新核实，不跳过核实）。";
            case NO_SAFE_SUPPORT -> "目标脚下没有安全的可站立实体方块。";
            case FEET_NOT_AIR -> "目标脚部空间被占用。";
            case HEAD_NOT_AIR -> "目标头部空间被占用。";
            case HAZARD_BLOCK -> "目标位置或附近存在水、岩浆或危险方块。";
            case ROUTE_UNKNOWN -> "航线站点不存在、未开放或你尚未亲自到访。";
            case ROUTE_NOT_OPEN -> "目标公共站点尚未开放。";
            case ROUTE_NOT_VISITED -> "你必须先亲自到访该公共站点。";
            case ROUTE_INVALID -> "航线站点配置无效。";
            case INACTIVE -> "传送券使用入口当前未开启或不可用。";
        };
    }
}
