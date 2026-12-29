package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1Models.SiteRef;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure-Java configuration parsing / physical-proof / prompt policy for the QA-only C4 native wiring.
 *
 * <p>No Bukkit/World/player access lives here. The native service reads the real loaded block and
 * feeds an immutable observation into {@link #checkAnchor(boolean, AnchorSpec, AnchorObservation)};
 * tests exercise the same rules without a Paper server. No parser ever loads or generates a chunk.
 */
public final class Era1C4WiringPolicy {
    private static final Set<String> AIR_LIKE = Set.of("AIR", "CAVE_AIR", "VOID_AIR");
    public static final Set<String> RELAY_ANCHOR_MATERIALS = Set.of("CRAFTING_TABLE", "FURNACE", "BARREL");
    public static final int MAX_TEAM_MEMBERS = 64;

    private Era1C4WiringPolicy() {}

    /** Configured concrete anchor: expected vanilla material + exact block coordinates. */
    public record AnchorSpec(String material, int x, int y, int z) {
        public AnchorSpec {
            material = material == null ? "" : material.trim().toUpperCase(Locale.ROOT);
        }
    }

    /** Main-thread loaded-block observation (never produced by loading a chunk). */
    public record AnchorObservation(boolean chunkLoaded, String actualMaterial, int x, int y, int z) {
        public AnchorObservation {
            actualMaterial = actualMaterial == null ? "" : actualMaterial.trim().toUpperCase(Locale.ROOT);
        }
    }

    public enum AnchorCheck {
        OK,
        CONFIG_INVALID,
        DOCK_REQUIRES_BARREL,
        COORD_MISMATCH,
        CHUNK_NOT_LOADED,
        MISSING_BLOCK,
        MATERIAL_MISMATCH
    }

    /** QA-pinned team facility registration source; no player command may populate this. */
    public record TeamFacilitySpec(String world, int x, int y, int z, String machineId, String teamId) {
        public TeamFacilitySpec {
            world = world == null ? "" : world.trim();
            machineId = machineId == null ? "" : machineId.trim();
            teamId = teamId == null ? "" : teamId.trim();
        }

        public String facilityKey() {
            return world + ":" + x + ":" + y + ":" + z;
        }
    }

    /**
     * Strict anchor syntax: {@code MATERIAL,X,Y,Z}. Materials use the vanilla enum-style upper-case
     * token; air-like tokens are rejected. Returns null on any malformed/out-of-range input.
     */
    public static AnchorSpec parseAnchor(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.trim().split(",", -1);
        if (parts.length != 4) return null;
        String material = parts[0].trim().toUpperCase(Locale.ROOT);
        if (!material.matches("[A-Z0-9_]{1,64}") || AIR_LIKE.contains(material)) return null;
        try {
            int x = Integer.parseInt(parts[1].trim());
            int y = Integer.parseInt(parts[2].trim());
            int z = Integer.parseInt(parts[3].trim());
            return new AnchorSpec(material, x, y, z);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** Strict relay anchor syntax: {@code X,Y,Z} integer triple. Returns null on malformed input. */
    public static int[] parseCoordTriple(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.trim().split(",", -1);
        if (parts.length != 3) return null;
        try {
            return new int[]{
                    Integer.parseInt(parts[0].trim()),
                    Integer.parseInt(parts[1].trim()),
                    Integer.parseInt(parts[2].trim())
            };
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** Exact task-36 frozen site identity check; never rewrites a mismatching frozen snapshot. */
    public static boolean expectedFrozenSites(java.util.Map<String, SiteRef> sites) {
        SiteRef terminal = sites.get(Era1C4Engine.NPC_TERMINAL_SITE_ID);
        if (terminal == null || terminal.worldName() == null) return false;
        String world = terminal.worldName();
        return exactSite(terminal, world, 36.5, 72, 36.5)
                && exactSite(sites.get(Era1C4Engine.LANDMARK_DOCK_BARREL), world, 84, 64, 39)
                && exactSite(sites.get(Era1C4Engine.LANDMARK_EAST_CAMP_A), world, 59, 62, 43)
                && exactSite(sites.get(Era1C4Engine.LANDMARK_EAST_CAMP_B), world, 77, 64, 39)
                && exactSite(sites.get("TEST_ONLY_C4_RELAY_FACILITY"), world, 1050, 70, 1050);
    }

    private static boolean exactSite(SiteRef site, String world, double x, double y, double z) {
        return site != null && world.equals(site.worldName()) && site.x() != null && site.y() != null
                && site.z() != null && site.x() == x && site.y() == y && site.z() == z;
    }

    /** Strict team facility syntax: {@code world,x,y,z,machineId,teamId}. */
    public static TeamFacilitySpec parseTeamFacility(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.trim().split(",", -1);
        if (parts.length != 6) return null;
        String world = parts[0].trim();
        String machineId = parts[4].trim();
        String teamId = parts[5].trim();
        if (!world.matches("[A-Za-z0-9_.:-]{1,64}")) return null;
        if (!machineId.matches("[A-Z0-9_]{2,64}")) return null;
        if (!teamId.matches("[A-Za-z0-9_.:-]{1,64}")) return null;
        try {
            int x = Integer.parseInt(parts[1].trim());
            int y = Integer.parseInt(parts[2].trim());
            int z = Integer.parseInt(parts[3].trim());
            return new TeamFacilitySpec(world, x, y, z, machineId, teamId);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** Strict single UUID parser (trimmed canonical form required by UUID.fromString). */
    public static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            String token = raw.trim();
            UUID id = UUID.fromString(token);
            return id.toString().equals(token) ? id : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** Strict bounded comma-separated UUID set; null/empty/malformed/too many returns null. */
    public static Set<UUID> parseUuidList(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.trim().split(",", -1);
        if (parts.length == 0 || parts.length > MAX_TEAM_MEMBERS) return null;
        LinkedHashSet<UUID> out = new LinkedHashSet<>();
        for (String part : parts) {
            UUID id = parseUuid(part);
            if (id == null) return null;
            out.add(id);
        }
        if (out.isEmpty()) return null;
        return Set.copyOf(out);
    }

    /**
     * Checks the configured concrete physical anchor against the loaded-block observation.
     * The dock landmark MUST be BARREL; the two east camps accept only the configured non-air
     * material at the configured coordinates (no arbitrary block as a historical marker).
     */
    public static AnchorCheck checkAnchor(
            boolean dockSite,
            AnchorSpec expected,
            AnchorObservation observation) {
        if (expected == null || observation == null) return AnchorCheck.CONFIG_INVALID;
        if (dockSite && !"BARREL".equals(expected.material())) return AnchorCheck.DOCK_REQUIRES_BARREL;
        if (expected.x() != observation.x()
                || expected.y() != observation.y()
                || expected.z() != observation.z()) {
            return AnchorCheck.COORD_MISMATCH;
        }
        if (!observation.chunkLoaded()) return AnchorCheck.CHUNK_NOT_LOADED;
        String actual = observation.actualMaterial();
        if (actual.isEmpty() || AIR_LIKE.contains(actual) || !actual.matches("[A-Z0-9_]{1,64}")) {
            return AnchorCheck.MISSING_BLOCK;
        }
        if (!expected.material().equals(actual)) return AnchorCheck.MATERIAL_MISMATCH;
        return AnchorCheck.OK;
    }

    public static boolean isAllowedRelayAnchorBlock(String material) {
        return material != null && RELAY_ANCHOR_MATERIALS.contains(material.trim().toUpperCase(Locale.ROOT));
    }

    /** The relay QA config anchor must pin exactly the frozen TEST_ONLY_C4_RELAY_FACILITY block. */
    public static boolean relayAnchorMatchesFrozenSite(int[] configuredAnchor, SiteRef frozenRelaySite) {
        if (configuredAnchor == null || configuredAnchor.length != 3 || frozenRelaySite == null) return false;
        if (frozenRelaySite.x() == null || frozenRelaySite.y() == null || frozenRelaySite.z() == null) return false;
        return configuredAnchor[0] == (int) Math.floor(frozenRelaySite.x())
                && configuredAnchor[1] == (int) Math.floor(frozenRelaySite.y())
                && configuredAnchor[2] == (int) Math.floor(frozenRelaySite.z());
    }

    /**
     * Actual ownership check for the QA-pinned team facility: the representative must have a real
     * land claim scope at the exact machine block, and every registered member must map to the SAME
     * claim. No nearby-player guessing and no unclaimed/wilderness facility is accepted.
     */
    public static boolean sameOwnedClaimForAll(
            TerritoryPolicy territory,
            TeamFacilitySpec spec,
            UUID representative,
            Set<UUID> members) {
        if (territory == null || spec == null || representative == null || members == null || members.isEmpty()) return false;
        if (members.size() > MAX_TEAM_MEMBERS || !members.contains(representative)) return false;
        FacilityScope repScope = territory.claimScopeAt(spec.world(), spec.x(), spec.y(), spec.z(), representative);
        if (repScope == null || repScope.kind() != ScopeKind.OWN_CLAIM) return false;
        for (UUID member : members) {
            if (member == null) return false;
            FacilityScope scope = territory.claimScopeAt(spec.world(), spec.x(), spec.y(), spec.z(), member);
            if (scope == null || scope.kind() != ScopeKind.OWN_CLAIM
                    || !repScope.scopeId().equals(scope.scopeId())) {
                return false;
            }
        }
        return true;
    }

    /** Minimal compatibility policy for completed-chapter /wq next reward guidance. */
    public enum CompletedRewardHint {
        CLAIM_AVAILABLE,
        SELECTED_CLAIM_DONE,
        RECONCILE_PENDING,
        ALREADY_CLAIMED
    }

    /**
     * C4 (and C3 compatibility): once the selectable reward has been claimed (choice DONE), never
     * show another "可领取" inducement even if a peripheral receipt is in another state. In-flight
     * deliveries ask for reconciliation, available items invite /wq rewards, otherwise no prompt.
     */
    public static CompletedRewardHint completedRewardHint(
            int chapterId,
            boolean poolAvailable,
            boolean choiceAvailable,
            boolean mementoAvailable,
            boolean poolInFlight,
            boolean choiceInFlight,
            boolean mementoInFlight,
            boolean choiceDone,
            boolean choicePresent) {
        if (poolInFlight || choiceInFlight || mementoInFlight) {
            return CompletedRewardHint.RECONCILE_PENDING;
        }
        if ((chapterId == 3 || chapterId == 4) && choicePresent && choiceDone) {
            return CompletedRewardHint.SELECTED_CLAIM_DONE;
        }
        if (poolAvailable || choiceAvailable || mementoAvailable) {
            return CompletedRewardHint.CLAIM_AVAILABLE;
        }
        return CompletedRewardHint.ALREADY_CLAIMED;
    }

    /** Convenience for tests/tools: names accepted by /wq report for the three frozen C4 landmarks. */
    public static List<String> reconReportNodes() {
        return List.of("dock", "camp_a", "camp_b", "relay");
    }

    /** Resolve a /wq report selector to the exact frozen siteRef id, or null when unknown. */
    public static String resolveReconNode(String selector) {
        if (selector == null) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "dock", "barrel", "pier", "c4_dock", "landmark_p1_dock_barrel" -> Era1C4Engine.LANDMARK_DOCK_BARREL;
            case "camp_a", "camp-a", "east_camp_a", "c4_camp_a", "landmark_p1_east_camp_a" -> Era1C4Engine.LANDMARK_EAST_CAMP_A;
            case "camp_b", "camp-b", "east_camp_b", "c4_camp_b", "landmark_p1_east_camp_b" -> Era1C4Engine.LANDMARK_EAST_CAMP_B;
            default -> null;
        };
    }

    /** Descriptive message list for a failed anchor check (used by native service). */
    public static String describeAnchorFailure(AnchorCheck check, AnchorSpec spec, AnchorObservation obs) {
        String actual = obs == null ? "-" : (obs.actualMaterial().isEmpty() ? "AIR" : obs.actualMaterial());
        return switch (check == null ? AnchorCheck.CONFIG_INVALID : check) {
            case CONFIG_INVALID -> "地标锚点配置缺失或格式非法（需 MATERIAL,X,Y,Z）。";
            case DOCK_REQUIRES_BARREL -> "码头地标配置锚点必须为 BARREL。";
            case COORD_MISMATCH -> "读取坐标与配置锚点不一致。";
            case CHUNK_NOT_LOADED -> "地标所在区块尚未加载；禁止强制加载区块，请步行接近后重试。";
            case MISSING_BLOCK -> "配置锚点处没有真实物理锚点方块（空气/无效）。";
            case MATERIAL_MISMATCH -> "配置锚点材料不符：期望 " + (spec == null ? "-" : spec.material()) + "，实际 " + actual;
            case OK -> "OK";
        };
    }

}
