package io.wasteland.progression;

import io.wasteland.progression.api.RegionState;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.bukkit.DyeColor;
import org.bukkit.Material;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Immutable, strictly validated region configuration plan loaded from regions.yml.
 * Pure-Java parser (SnakeYAML SafeConstructor) with zero live-server dependency so
 * offline CLI validation (RegionConfigValidator) and unit tests execute cleanly.
 */
final class RegionPlan {
    static final int CURRENT_SCHEMA = 1;
    static final int DEFAULT_SCAN_TICKS = 100;
    static final int DEFAULT_DAILY_SUPPLY_RETENTION_DAYS = 14;
    static final int MIN_DAILY_SUPPLY_RETENTION_DAYS = 2;
    static final int MAX_DAILY_SUPPLY_RETENTION_DAYS = 365;
    static final int MAX_DAILY_SUPPLY_STACKS = 4;
    static final int MAX_DAILY_SUPPLY_TOTAL_ITEMS = 16;
    static final int MAX_GOAL_TARGET = 100_000;
    static final int MAX_REWARD_STACK_AMOUNT = 32;
    static final int MAX_VOYAGE_BOUNDS_SPAN = 1024;
    static final double DEFAULT_CORRIDOR_DEVIATION = 48.0;

    static final Set<String> VALID_GOAL_KINDS = Set.of(
            "visit", "kill", "donate", "sf", "sfplace", "boat_route", "voyage"
    );

    static final Set<String> DAILY_SUPPLY_ALLOWED_MATERIALS = Set.of(
            "BREAD", "BAKED_POTATO", "COOKED_BEEF", "GOLDEN_CARROT", "APPLE",
            "TORCH", "SOUL_TORCH", "COAL", "CHARCOAL", "LANTERN", "ARROW",
            "PAPER", "STRING", "GLASS_BOTTLE", "OAK_BOAT", "SPRUCE_BOAT"
    );

    static final Set<String> FORBIDDEN_REWARD_MATERIALS = Set.of(
            "ELYTRA", "TOTEM_OF_UNDYING", "ENCHANTED_GOLDEN_APPLE", "BEACON",
            "NETHER_STAR", "TRIDENT", "MACE", "SPAWNER", "TRIAL_SPAWNER",
            "COMMAND_BLOCK", "CHAIN_COMMAND_BLOCK", "REPEATING_COMMAND_BLOCK",
            "BEDROCK", "BARRIER", "END_CRYSTAL", "DRAGON_EGG", "HEAVY_CORE",
            "DEBUG_STICK", "STRUCTURE_BLOCK", "JIGSAW", "LIGHT"
    );

    static final Set<String> FORBIDDEN_REWARD_TYPES = Set.of(
            "CURRENCY", "MONEY", "ECO", "COIN", "COINS", "COMMAND", "CMD",
            "RESEARCH", "RESEARCH_UNLOCK", "SF_RESEARCH", "SF_UNLOCK",
            "SF", "SF_ITEM", "SLIMEFUN", "SLIMEFUN_ITEM", "RANDOM", "LOOT_TABLE", "GACHA"
    );

    static final Set<String> VALID_KILL_ARGS = Set.of(
            "managed", "frost", "SWARMER", "FROST", "RUNNER", "TANK",
            "NURSE", "SPITTER", "SCORCHED", "PSYCHOPATH", "WEBBER", "MINER", "BURSTER", "VETERAN"
    );

    static final Set<String> VALID_BANNER_PATTERNS = Set.of(
            "BASE", "BORDER", "BRICKS", "CIRCLE", "CREEPER", "CROSS", "CURLY_BORDER",
            "DIAGONAL_LEFT", "DIAGONAL_RIGHT", "DIAGONAL_UP_LEFT", "DIAGONAL_UP_RIGHT",
            "FLOW", "FLOWER", "GLOBE", "GRADIENT", "GRADIENT_UP", "GUSTER",
            "HALF_HORIZONTAL", "HALF_HORIZONTAL_BOTTOM", "HALF_VERTICAL", "HALF_VERTICAL_RIGHT",
            "MOJANG", "PIGLIN", "RHOMBUS", "SKULL", "SMALL_STRIPES",
            "SQUARE_BOTTOM_LEFT", "SQUARE_BOTTOM_RIGHT", "SQUARE_TOP_LEFT", "SQUARE_TOP_RIGHT",
            "STRAIGHT_CROSS", "STRIPE_BOTTOM", "STRIPE_CENTER", "STRIPE_DOWNLEFT",
            "STRIPE_DOWNRIGHT", "STRIPE_LEFT", "STRIPE_MIDDLE", "STRIPE_RIGHT", "STRIPE_TOP",
            "TRIANGLE_BOTTOM", "TRIANGLE_TOP", "TRIANGLES_BOTTOM", "TRIANGLES_TOP"
    );

    /**
     * TileState materials that hold inventories, cooking items, timers, PDC, or complex NBT that
     * cannot be losslessly snapshotted & restored by managed_anchors. Strictly forbidden in anchors.
     */
    private static final Set<String> UNSUPPORTED_TILE_EXACT = Set.of(
            "CHEST", "TRAPPED_CHEST", "ENDER_CHEST", "BARREL", "HOPPER", "DROPPER", "DISPENSER",
            "FURNACE", "BLAST_FURNACE", "SMOKER", "BREWING_STAND", "CAMPFIRE", "SOUL_CAMPFIRE",
            "BEACON", "LECTERN", "JUKEBOX", "DECORATED_POT", "CHISELED_BOOKSHELF", "CRAFTER",
            "BEEHIVE", "BEE_NEST", "CONDUIT", "ENCHANTING_TABLE", "BELL",
            "SCULK_SENSOR", "CALIBRATED_SCULK_SENSOR", "SCULK_SHRIEKER", "SCULK_CATALYST",
            "SUSPICIOUS_SAND", "SUSPICIOUS_GRAVEL", "TRIAL_SPAWNER", "VAULT", "SPAWNER",
            "COMMAND_BLOCK", "CHAIN_COMMAND_BLOCK", "REPEATING_COMMAND_BLOCK",
            "STRUCTURE_BLOCK", "JIGSAW", "DAYLIGHT_DETECTOR", "COMPARATOR", "FLOWER_POT",
            "END_GATEWAY", "END_PORTAL", "MOVING_PISTON"
    );

    /** Common stateful blocks that carry BlockData properties and therefore MUST specify explicit [...] predicates in CRITICAL expected_before. */
    private static final Set<String> STATEFUL_CRITICAL_EXACT = Set.of(
            "COPPER_BULB", "EXPOSED_COPPER_BULB", "WEATHERED_COPPER_BULB", "OXIDIZED_COPPER_BULB",
            "WAXED_COPPER_BULB", "WAXED_EXPOSED_COPPER_BULB", "WAXED_WEATHERED_COPPER_BULB", "WAXED_OXIDIZED_COPPER_BULB",
            "LANTERN", "SOUL_LANTERN", "REDSTONE_LAMP", "REDSTONE_TORCH", "REDSTONE_WALL_TORCH",
            "LEVER", "REPEATER", "OBSERVER", "PISTON", "STICKY_PISTON", "IRON_BARS", "CHAIN",
            "LIGHTNING_ROD", "END_ROD", "REDSTONE_WIRE"
    );

    enum TransitionMode { IMMEDIATE, SAFE_DAWN }
    enum AnchorSeverity { CRITICAL, DECORATIVE }
    enum AnchorKind { LIGHT, BANNER, BLOCK_TOGGLE, SIGN, MARKER_ONLY }
    enum RewardCategory { FUNCTIONAL, DISPLAY, SOCIAL, DETERMINISTIC }

    record BlockPos(int x, int y, int z) {
        String key() { return x + "," + y + "," + z; }
        String coordKey() { return x + "_" + y + "_" + z; }
        int chunkX() { return x >> 4; }
        int chunkZ() { return z >> 4; }
    }

    record ChunkPos(int x, int z) {
        String key() { return x + ":" + z; }
    }

    record Checkpoint(int x, int y, int z, int radius) {
        boolean contains(double px, double py, double pz) {
            double dx = px - (x + 0.5), dy = py - y, dz = pz - (z + 0.5);
            return dx * dx + dy * dy + dz * dz <= (double) radius * radius;
        }
        boolean containsHorizontalAndY(double px, double py, double pz) {
            double dx = px - (x + 0.5), dz = pz - (z + 0.5);
            return dx * dx + dz * dz <= (double) radius * radius && Math.abs(py - y) <= Math.max(6.0, radius);
        }
        double horizontalDistanceTo(Checkpoint other) {
            return Math.hypot(x - other.x, z - other.z);
        }
    }

    record Prerequisites(int minEra, List<Integer> requiredChapters, List<String> requiredRegions) {
        static final Prerequisites NONE = new Prerequisites(0, List.of(), List.of());
    }

    record Bounds(
            String world,
            BlockPos center,
            int discoverRadius,
            int activeRadius,
            int safeRadius,
            boolean allowRegionDonation,
            List<ChunkPos> protectedCoreChunks,
            List<BlockPos> readonlyPreservedBlocks
    ) {
        boolean inDiscoverRadius(String w, double x, double y, double z) {
            return world.equals(w) && distSq(x, y, z) <= (double) discoverRadius * discoverRadius;
        }

        boolean inActiveRadius(String w, double x, double y, double z) {
            return world.equals(w) && distSq(x, y, z) <= (double) activeRadius * activeRadius;
        }

        boolean inSafeRadius(String w, double x, double y, double z) {
            return safeRadius > 0 && world.equals(w) && distSq(x, y, z) <= (double) safeRadius * safeRadius;
        }

        private double distSq(double x, double y, double z) {
            double dx = x - (center.x() + 0.5), dy = y - center.y(), dz = z - (center.z() + 0.5);
            return dx * dx + dy * dy + dz * dz;
        }
    }

    record TransitionPolicy(TransitionMode toInvestigating, TransitionMode toRepairing, TransitionMode toRestored) {
        static final TransitionPolicy DEFAULT = new TransitionPolicy(
                TransitionMode.IMMEDIATE, TransitionMode.IMMEDIATE, TransitionMode.SAFE_DAWN);
    }

    record BoatRouteSpec(
            List<Checkpoint> checkpoints,
            boolean ordered,
            boolean requireWater,
            boolean allowBlockShips,
            boolean allowBoatSwap,
            boolean oncePerPlayer,
            int routeTimeoutSeconds,
            long minCheckpointIntervalMs,
            double maxJumpDistance,
            double maxCorridorDeviation
    ) {
        BoatRouteSpec(
                List<Checkpoint> checkpoints,
                boolean ordered,
                boolean requireWater,
                boolean allowBlockShips,
                boolean allowBoatSwap,
                boolean oncePerPlayer,
                int routeTimeoutSeconds,
                long minCheckpointIntervalMs,
                double maxJumpDistance) {
            this(checkpoints, ordered, requireWater, allowBlockShips, allowBoatSwap, oncePerPlayer,
                    routeTimeoutSeconds, minCheckpointIntervalMs, maxJumpDistance, DEFAULT_CORRIDOR_DEVIATION);
        }
    }

    /**
     * Mandatory bounded supply-route scope for `voyage` goals so arbitrary-world sailing never scores.
     */
    record VoyageScope(
            boolean allowBlockShips,
            boolean requireWater,
            boolean allowBoatSwap,
            double maxJumpDistance,
            boolean useRegionActiveBounds,
            BlockPos routeCenter,
            int routeRadius,
            Integer minX,
            Integer maxX,
            Integer minZ,
            Integer maxZ,
            Integer minY,
            Integer maxY
    ) {
        boolean hasExplicitBox() {
            return minX != null && maxX != null && minZ != null && maxZ != null;
        }

        boolean hasExplicitRadius() {
            return routeCenter != null && routeRadius > 0;
        }

        boolean contains(String expectedWorld, Bounds regionBounds, String world, double x, double y, double z) {
            if (expectedWorld == null || !expectedWorld.equals(world)) return false;
            if (hasExplicitBox()) {
                if (x < minX || x > maxX + 1.0 || z < minZ || z > maxZ + 1.0) return false;
                if (minY != null && y < minY) return false;
                if (maxY != null && y > maxY) return false;
                return true;
            }
            if (hasExplicitRadius()) {
                double dx = x - (routeCenter.x() + 0.5);
                double dz = z - (routeCenter.z() + 0.5);
                return dx * dx + dz * dz <= (double) routeRadius * routeRadius
                        && Math.abs(y - routeCenter.y()) <= Math.max(24.0, routeRadius);
            }
            return useRegionActiveBounds && regionBounds != null && regionBounds.inActiveRadius(world, x, y, z);
        }
    }

    record RegionGoal(
            String key,
            String title,
            String kind,
            String arg,
            int target,
            double weight,
            boolean inRegion,
            List<BlockPos> installSlots,
            BoatRouteSpec boatRoute,
            VoyageScope voyageScope
    ) {
        RegionGoal {
            installSlots = installSlots == null ? List.of() : List.copyOf(installSlots);
        }

        boolean isDonation() {
            return kind.equals("donate") || kind.equals("sf");
        }

        boolean hasInstallSlots() {
            return !installSlots.isEmpty();
        }

        boolean matchesInstallSlot(int x, int y, int z) {
            for (BlockPos p : installSlots) {
                if (p.x() == x && p.y() == y && p.z() == z) return true;
            }
            return false;
        }

        boolean matchesInstallSlotKey(String coordKey) {
            if (coordKey == null) return false;
            for (BlockPos p : installSlots) {
                if (p.coordKey().equals(coordKey)) return true;
            }
            return false;
        }

        List<String> allowedMachineIds() {
            if (!kind.equals("sfplace") || arg == null || arg.isBlank()) return List.of();
            return Arrays.stream(arg.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
        }
    }

    record BannerPatternSpec(String patternType, String dyeColor) {}

    record DeterministicItemReward(String material, int amount) {}

    record DisplayBannerReward(String material, String name, List<String> lore, List<BannerPatternSpec> patterns) {}

    record RewardBundle(
            List<DeterministicItemReward> deterministicItems,
            List<DisplayBannerReward> displayBanners,
            String socialAnnouncement,
            List<String> functionalTags
    ) {
        static final RewardBundle EMPTY = new RewardBundle(List.of(), List.of(), "", List.of());

        int inventorySlotsRequired() {
            return deterministicItems.size() + displayBanners.size();
        }

        boolean hasDeliverableItems() {
            return inventorySlotsRequired() > 0;
        }

        Set<RewardCategory> presentCategories() {
            EnumSet<RewardCategory> set = EnumSet.noneOf(RewardCategory.class);
            if (!deterministicItems.isEmpty()) set.add(RewardCategory.DETERMINISTIC);
            if (!displayBanners.isEmpty()) set.add(RewardCategory.DISPLAY);
            if (socialAnnouncement != null && !socialAnnouncement.isBlank()) set.add(RewardCategory.SOCIAL);
            if (!functionalTags.isEmpty()) set.add(RewardCategory.FUNCTIONAL);
            return Collections.unmodifiableSet(set);
        }
    }

    record StageSpec(
            RegionState stage,
            Prerequisites prerequisites,
            double minScore,
            List<RegionGoal> goals,
            Map<String, RegionGoal> goalsByKey,
            RewardBundle milestoneReward
    ) {}

    record HonorSpec(
            double distinguishedMinScore,
            int distinguishedMinGoals,
            int distinguishedMaxCount,
            String distinguishedTitleTag,
            RewardBundle distinguishedReward
    ) {
        static final HonorSpec DEFAULT = new HonorSpec(40.0, 2, 3, "", RewardBundle.EMPTY);
    }

    record StoryReplaySpec(
            boolean enabled,
            String title,
            List<String> summaryLines,
            List<String> linkedPersonalQuests
    ) {
        static final StoryReplaySpec DISABLED = new StoryReplaySpec(false, "", List.of(), List.of());
    }

    /**
     * Pre-state matcher supporting Material plus BlockData properties.
     * - matches(...) checks material and all declared requiredProperties (subset match, used for DECORATIVE).
     * - matchesExact(...) enforces full canonical BlockData property set equality (used for CRITICAL anchors).
     */
    record BlockStateMatcher(String material, Map<String, String> requiredProperties) {
        boolean matches(String actualMaterial, String actualBlockDataString) {
            if (actualMaterial == null || !material.equalsIgnoreCase(actualMaterial)) return false;
            if (requiredProperties.isEmpty()) return true;
            Map<String, String> actualProps = parseBlockDataProps(actualBlockDataString);
            for (var e : requiredProperties.entrySet()) {
                String actualVal = actualProps.get(e.getKey());
                if (actualVal == null || !actualVal.equalsIgnoreCase(e.getValue())) return false;
            }
            return true;
        }

        boolean matchesExact(String actualMaterial, String actualBlockDataString) {
            if (actualMaterial == null || !material.equalsIgnoreCase(actualMaterial)) return false;
            Map<String, String> actualProps = parseBlockDataProps(actualBlockDataString);
            if (actualProps.size() != requiredProperties.size()) return false;
            for (var e : requiredProperties.entrySet()) {
                String actualVal = actualProps.get(e.getKey());
                if (actualVal == null || !actualVal.equalsIgnoreCase(e.getValue())) return false;
            }
            return true;
        }

        String canonical() {
            if (requiredProperties.isEmpty()) return material;
            StringBuilder sb = new StringBuilder(material).append('[');
            boolean first = true;
            for (var e : new TreeMap<>(requiredProperties).entrySet()) {
                if (!first) sb.append(',');
                sb.append(e.getKey()).append('=').append(e.getValue());
                first = false;
            }
            return sb.append(']').toString();
        }
    }

    record AnchorStateSpec(
            String material,
            Map<String, String> blockDataProperties,
            List<BannerPatternSpec> bannerPatterns,
            List<String> signLines
    ) {
        boolean matchesActual(String actualMaterial, String actualBlockDataString) {
            return new BlockStateMatcher(material, blockDataProperties).matches(actualMaterial, actualBlockDataString);
        }

        String toBlockDataString() {
            String lower = "minecraft:" + material.toLowerCase(Locale.ROOT);
            if (blockDataProperties.isEmpty()) return lower;
            StringBuilder sb = new StringBuilder(lower).append('[');
            boolean first = true;
            for (var e : new TreeMap<>(blockDataProperties).entrySet()) {
                if (!first) sb.append(',');
                sb.append(e.getKey()).append('=').append(e.getValue());
                first = false;
            }
            return sb.append(']').toString();
        }
    }

    record ManagedAnchor(
            String id,
            AnchorKind kind,
            AnchorSeverity severity,
            BlockPos pos,
            List<BlockStateMatcher> expectedBefore,
            Map<RegionState, AnchorStateSpec> states
    ) {}

    record NpcBinding(
            String npcName,
            Map<RegionState, String> displayNames,
            Map<RegionState, List<String>> dialogues,
            boolean openMenuOnClick,
            boolean glowingOnRestored
    ) {}

    record DailySupplySpec(
            boolean enabled,
            List<DeterministicItemReward> items
    ) {
        static final DailySupplySpec DISABLED = new DailySupplySpec(false, List.of());
    }

    record AirdropPadSpec(boolean enabled, BlockPos pos) {
        static final AirdropPadSpec DISABLED = new AirdropPadSpec(false, null);
    }

    record BlueMapMarkerSpec(boolean enabled, String setId, String setLabel, String publicSummaryRestored) {
        static final BlueMapMarkerSpec DISABLED = new BlueMapMarkerSpec(false, "wasteland_regions", "废土复兴区域", "");
    }

    record RestoredFeatures(
            boolean safeZoneSuppressNormalSpawns,
            DailySupplySpec dailySupply,
            AirdropPadSpec airdropPad,
            BlueMapMarkerSpec blueMapMarker
    ) {
        static final RestoredFeatures DEFAULT = new RestoredFeatures(
                false, DailySupplySpec.DISABLED, AirdropPadSpec.DISABLED, BlueMapMarkerSpec.DISABLED);
    }

    record RegionDef(
            String id,
            String title,
            boolean publicVisible,
            boolean hideUntilDiscovered,
            Map<RegionState, String> publicSummaries,
            Prerequisites prerequisites,
            Bounds bounds,
            TransitionPolicy transitionPolicy,
            StageSpec investigating,
            StageSpec repairing,
            HonorSpec honors,
            StoryReplaySpec storyReplay,
            List<ManagedAnchor> managedAnchors,
            List<NpcBinding> npcs,
            RestoredFeatures restoredFeatures,
            String fingerprint
    ) {
        StageSpec stageSpec(RegionState state) {
            return switch (state) {
                case INVESTIGATING -> investigating;
                case REPAIRING -> repairing;
                default -> null;
            };
        }

        Optional<RegionGoal> findGoal(String goalKey) {
            if (goalKey == null) return Optional.empty();
            RegionGoal g = investigating.goalsByKey().get(goalKey);
            if (g != null) return Optional.of(g);
            return Optional.ofNullable(repairing.goalsByKey().get(goalKey));
        }

        Optional<ManagedAnchor> findAnchor(String anchorId) {
            if (anchorId == null) return Optional.empty();
            for (ManagedAnchor a : managedAnchors) {
                if (a.id().equals(anchorId)) return Optional.of(a);
            }
            return Optional.empty();
        }

        Optional<RegionState> stageOfGoal(String goalKey) {
            if (investigating.goalsByKey().containsKey(goalKey)) return Optional.of(RegionState.INVESTIGATING);
            if (repairing.goalsByKey().containsKey(goalKey)) return Optional.of(RegionState.REPAIRING);
            return Optional.empty();
        }

        List<RegionGoal> allGoals() {
            List<RegionGoal> out = new ArrayList<>(investigating.goals().size() + repairing.goals().size());
            out.addAll(investigating.goals());
            out.addAll(repairing.goals());
            return Collections.unmodifiableList(out);
        }

        String summaryFor(RegionState state) {
            String s = publicSummaries.get(state);
            if (s != null && !s.isBlank()) return s;
            return switch (state) {
                case UNDISCOVERED -> "尚未探明该区域状况。";
                case INVESTIGATING -> "正在进行现场勘查与调查。";
                case REPAIRING -> "正在开展设施抢修与恢复。";
                case RESTORED -> restoredFeatures.blueMapMarker().publicSummaryRestored().isBlank()
                        ? "该区域设施已恢复正常运行。"
                        : restoredFeatures.blueMapMarker().publicSummaryRestored();
            };
        }
    }

    final int schema;
    final boolean enabled;
    final String defaultWorld;
    final int discoveryScanTicks;
    final int dailySupplyRetentionDays;
    final List<RegionDef> regions;
    final Map<String, RegionDef> regionsById;

    RegionPlan(int schema, boolean enabled, String defaultWorld, int discoveryScanTicks, List<RegionDef> regions) {
        this(schema, enabled, defaultWorld, discoveryScanTicks, DEFAULT_DAILY_SUPPLY_RETENTION_DAYS, regions);
    }

    RegionPlan(int schema, boolean enabled, String defaultWorld, int discoveryScanTicks, int dailySupplyRetentionDays, List<RegionDef> regions) {
        this.schema = schema;
        this.enabled = enabled;
        this.defaultWorld = Objects.requireNonNull(defaultWorld);
        this.discoveryScanTicks = discoveryScanTicks;
        this.dailySupplyRetentionDays = dailySupplyRetentionDays;
        this.regions = List.copyOf(regions);
        Map<String, RegionDef> map = new LinkedHashMap<>();
        for (RegionDef r : regions) map.put(r.id(), r);
        this.regionsById = Collections.unmodifiableMap(map);
    }

    static RegionPlan emptyDisabled(String world) {
        return new RegionPlan(CURRENT_SCHEMA, false, world == null || world.isBlank() ? "wasteland" : world,
                DEFAULT_SCAN_TICKS, DEFAULT_DAILY_SUPPLY_RETENTION_DAYS, List.of());
    }

    Optional<RegionDef> region(String id) {
        return Optional.ofNullable(regionsById.get(id));
    }

    static RegionPlan parse(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    static RegionPlan parse(InputStream stream) throws IOException {
        if (stream == null) throw new IOException("missing regions.yml");
        try (stream) {
            return parse(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    static RegionPlan parse(String yamlContent) {
        var result = RegionConfigValidator.validate(yamlContent);
        if (!result.valid()) {
            throw new IllegalArgumentException("Invalid regions.yml: " + String.join("; ", result.errors()));
        }
        return result.plan();
    }

    static Map<String, String> parseBlockDataProps(String blockData) {
        if (blockData == null || blockData.isBlank()) return Map.of();
        int l = blockData.indexOf('[');
        int r = blockData.lastIndexOf(']');
        if (l < 0 || r <= l + 1) return Map.of();
        Map<String, String> props = new LinkedHashMap<>();
        String body = blockData.substring(l + 1, r);
        for (String pair : body.split(",")) {
            String trimmed = pair.trim();
            if (trimmed.isEmpty()) continue;
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq >= trimmed.length() - 1) continue;
            props.put(trimmed.substring(0, eq).trim().toLowerCase(Locale.ROOT),
                    trimmed.substring(eq + 1).trim().toLowerCase(Locale.ROOT));
        }
        return Collections.unmodifiableMap(props);
    }

    static BlockStateMatcher parseBlockStateMatcher(String spec) {
        if (spec == null || spec.isBlank()) throw new IllegalArgumentException("blank expected_before spec");
        String s = spec.trim();
        String matPart = s;
        Map<String, String> props = new LinkedHashMap<>();
        int l = s.indexOf('[');
        if (l >= 0) {
            if (!s.endsWith("]")) throw new IllegalArgumentException("malformed BlockData selector: " + spec);
            matPart = s.substring(0, l).trim();
            String body = s.substring(l + 1, s.length() - 1).trim();
            if (!body.isEmpty()) {
                for (String pair : body.split(",")) {
                    String[] kv = pair.trim().split("=", -1);
                    if (kv.length != 2 || kv[0].isBlank() || kv[1].isBlank()
                            || !kv[0].trim().matches("[a-z0-9_]{1,32}")
                            || !kv[1].trim().matches("[a-z0-9_]{1,32}")) {
                        throw new IllegalArgumentException("invalid BlockData predicate: " + spec);
                    }
                    props.put(kv[0].trim().toLowerCase(Locale.ROOT), kv[1].trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        String matUpper = matPart.startsWith("minecraft:") ? matPart.substring(10).toUpperCase(Locale.ROOT) : matPart.toUpperCase(Locale.ROOT);
        Material mat = Material.matchMaterial(matUpper);
        if (mat == null || mat.isLegacy()) throw new IllegalArgumentException("unknown Material in expected_before: " + spec);
        return new BlockStateMatcher(mat.name(), Collections.unmodifiableMap(props));
    }

    static boolean isKnownMaterial(String name) {
        if (name == null || name.isBlank()) return false;
        Material m = Material.matchMaterial(name.trim().toUpperCase(Locale.ROOT));
        return m != null && !m.isLegacy();
    }

    static boolean isAirMaterial(String name) {
        if (name == null) return true;
        String u = name.trim().toUpperCase(Locale.ROOT);
        return u.equals("AIR") || u.equals("CAVE_AIR") || u.equals("VOID_AIR");
    }

    static boolean isUnsupportedTileMaterial(String matName) {
        if (matName == null || matName.isBlank()) return true;
        String u = matName.trim().toUpperCase(Locale.ROOT);
        if (UNSUPPORTED_TILE_EXACT.contains(u)) return true;
        if (u.endsWith("_SHULKER_BOX") || u.equals("SHULKER_BOX")) return true;
        if (u.endsWith("_CHEST") || u.contains("COMMAND_BLOCK")) return true;
        if (u.endsWith("_SKULL") || u.endsWith("_HEAD") || u.endsWith("_WALL_SKULL") || u.endsWith("_WALL_HEAD")) return true;
        if (u.endsWith("_BED") || u.startsWith("POTTED_")) return true;
        if (u.endsWith("_HANGING_SIGN") || u.endsWith("_WALL_HANGING_SIGN")) return true;
        if (u.contains("SHELF")) return true;
        return false;
    }

    static boolean requiresExplicitBlockDataForCritical(String matName) {
        if (matName == null || matName.isBlank() || isAirMaterial(matName)) return false;
        String u = matName.trim().toUpperCase(Locale.ROOT);
        if (STATEFUL_CRITICAL_EXACT.contains(u)) return true;
        return u.endsWith("_BANNER") || u.endsWith("_SIGN") || u.endsWith("_WALL_TORCH")
                || u.endsWith("_DOOR") || u.endsWith("_TRAPDOOR") || u.endsWith("_FENCE_GATE")
                || u.endsWith("_BUTTON") || u.endsWith("_STAIRS") || u.endsWith("_SLAB")
                || u.endsWith("_FENCE") || u.endsWith("_WALL") || u.endsWith("_PANE");
    }

    static boolean isForbiddenRewardMaterial(String matName) {
        if (matName == null || matName.isBlank()) return true;
        String u = matName.trim().toUpperCase(Locale.ROOT);
        if (FORBIDDEN_REWARD_MATERIALS.contains(u)) return true;
        if (u.startsWith("NETHERITE_")) return true;
        if (u.endsWith("_SHULKER_BOX") || u.equals("SHULKER_BOX")) return true;
        if (u.endsWith("_SPAWN_EGG")) return true;
        if (u.contains("COMMAND_BLOCK")) return true;
        if (u.equals("DIAMOND_SWORD") || u.equals("DIAMOND_AXE") || u.equals("DIAMOND_HELMET")
                || u.equals("DIAMOND_CHESTPLATE") || u.equals("DIAMOND_LEGGINGS") || u.equals("DIAMOND_BOOTS")
                || u.equals("DIAMOND_PICKAXE") || u.equals("BOW") || u.equals("CROSSBOW")) {
            return true;
        }
        return false;
    }

    static boolean isValidBannerMaterial(String matName) {
        if (!isKnownMaterial(matName)) return false;
        String u = matName.trim().toUpperCase(Locale.ROOT);
        return u.endsWith("_BANNER") && !u.endsWith("_WALL_BANNER");
    }

    static boolean isValidDyeColor(String colorName) {
        if (colorName == null || colorName.isBlank()) return false;
        try {
            DyeColor.valueOf(colorName.trim().toUpperCase(Locale.ROOT));
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /**
     * Comprehensive per-region structural fingerprint protecting coordinates, bounds, anchors,
     * install slots, boat route checkpoints/rules, voyage bounds, prerequisites, transition policy,
     * structural rewards/honors, and restored features.
     *
     * Strictly EXCLUDES ordinary prose fields (region title, summaries, goal titles, banner
     * display names/lore, social announcements, honors title tags, story replay prose, NPC
     * display names/dialogues, BlueMap labels/summaries) so copy edits NEVER invalidate state.
     */
    static String computeRegionFingerprint(
            String regionId,
            boolean publicVisible,
            boolean hideUntilDiscovered,
            Prerequisites prerequisites,
            Bounds bounds,
            TransitionPolicy transitionPolicy,
            StageSpec investigating,
            StageSpec repairing,
            HonorSpec honors,
            StoryReplaySpec storyReplay,
            List<ManagedAnchor> managedAnchors,
            List<NpcBinding> npcs,
            RestoredFeatures restoredFeatures) {
        StringBuilder sb = new StringBuilder();
        sb.append("v2|region=").append(regionId)
          .append("|pub=").append(publicVisible)
          .append("|hide=").append(hideUntilDiscovered);

        sb.append("|prereq=");
        appendPrereqs(sb, prerequisites);

        sb.append("|bounds=").append(bounds.world())
          .append('@').append(bounds.center().key())
          .append(":dr=").append(bounds.discoverRadius())
          .append(":ar=").append(bounds.activeRadius())
          .append(":sr=").append(bounds.safeRadius())
          .append(":rd=").append(bounds.allowRegionDonation())
          .append(":cc=");
        bounds.protectedCoreChunks().stream().map(ChunkPos::key).sorted().forEach(k -> sb.append(k).append(','));
        sb.append(":ro=");
        bounds.readonlyPreservedBlocks().stream().map(BlockPos::key).sorted().forEach(k -> sb.append(k).append(','));

        sb.append("|tp=").append(transitionPolicy.toInvestigating().name())
          .append(',').append(transitionPolicy.toRepairing().name())
          .append(',').append(transitionPolicy.toRestored().name());

        sb.append('|');
        appendStageFingerprint(sb, investigating);
        sb.append('|');
        appendStageFingerprint(sb, repairing);

        sb.append("|honors=").append(String.format(Locale.ROOT, "%.4f", honors.distinguishedMinScore()))
          .append(':').append(honors.distinguishedMinGoals())
          .append(':').append(honors.distinguishedMaxCount())
          .append(':');
        appendRewardStructural(sb, honors.distinguishedReward());

        sb.append("|replay=").append(storyReplay.enabled()).append(':');
        storyReplay.linkedPersonalQuests().stream().sorted().forEach(q -> sb.append(q).append(','));

        sb.append("|anchors=");
        managedAnchors.stream().sorted(Comparator.comparing(ManagedAnchor::id)).forEach(a -> {
            sb.append(a.id()).append(':').append(a.kind().name()).append(':').append(a.severity().name())
              .append('@').append(a.pos().key()).append(":eb=");
            a.expectedBefore().stream().map(BlockStateMatcher::canonical).sorted().forEach(e -> sb.append(e).append(','));
            sb.append(":st=");
            for (RegionState st : RegionState.values()) {
                AnchorStateSpec sp = a.states().get(st);
                if (sp == null) continue;
                sb.append(st.name()).append('=').append(sp.material()).append('[');
                new TreeMap<>(sp.blockDataProperties()).forEach((k, v) -> sb.append(k).append('=').append(v).append(','));
                sb.append("]pat=");
                sp.bannerPatterns().forEach(p -> sb.append(p.patternType()).append(':').append(p.dyeColor()).append(','));
                sb.append("sign=");
                sp.signLines().forEach(l -> sb.append(l).append('\u001f'));
                sb.append(';');
            }
            sb.append('|');
        });

        sb.append("|npcs=");
        npcs.stream().sorted(Comparator.comparing(NpcBinding::npcName)).forEach(n ->
                sb.append(n.npcName()).append(':').append(n.openMenuOnClick()).append(':').append(n.glowingOnRestored()).append(';'));

        sb.append("|restored=").append(restoredFeatures.safeZoneSuppressNormalSpawns())
          .append(":ds=").append(restoredFeatures.dailySupply().enabled()).append('[');
        restoredFeatures.dailySupply().items().forEach(i -> sb.append(i.material()).append('*').append(i.amount()).append(','));
        sb.append("]:ap=").append(restoredFeatures.airdropPad().enabled()).append('@')
          .append(restoredFeatures.airdropPad().pos() == null ? "none" : restoredFeatures.airdropPad().pos().key())
          .append(":bm=").append(restoredFeatures.blueMapMarker().enabled()).append(':')
          .append(restoredFeatures.blueMapMarker().setId());

        return UUID.nameUUIDFromBytes(sb.toString().getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static void appendPrereqs(StringBuilder sb, Prerequisites p) {
        if (p == null) {
            sb.append("none");
            return;
        }
        sb.append(p.minEra()).append(":ch=");
        p.requiredChapters().stream().sorted().forEach(c -> sb.append(c).append(','));
        sb.append(":rr=");
        p.requiredRegions().stream().sorted().forEach(r -> sb.append(r).append(','));
    }

    private static void appendRewardStructural(StringBuilder sb, RewardBundle rb) {
        if (rb == null) {
            sb.append("empty");
            return;
        }
        sb.append("det[");
        rb.deterministicItems().forEach(i -> sb.append(i.material()).append('*').append(i.amount()).append(','));
        sb.append("]ban[");
        rb.displayBanners().forEach(b -> {
            sb.append(b.material()).append('(');
            b.patterns().forEach(p -> sb.append(p.patternType()).append(':').append(p.dyeColor()).append(','));
            sb.append("),");
        });
        sb.append("]ft[");
        rb.functionalTags().stream().sorted().forEach(t -> sb.append(t).append(','));
        sb.append(']');
    }

    private static void appendStageFingerprint(StringBuilder sb, StageSpec stage) {
        sb.append(stage.stage().name()).append(":prereq=");
        appendPrereqs(sb, stage.prerequisites());
        sb.append(":minScore=").append(String.format(Locale.ROOT, "%.4f", stage.minScore()))
          .append(":rew=");
        appendRewardStructural(sb, stage.milestoneReward());
        sb.append('[');
        stage.goals().stream().sorted(Comparator.comparing(RegionGoal::key)).forEach(g -> {
            sb.append(g.key()).append(':').append(g.kind()).append(':').append(g.arg())
              .append(':').append(g.target()).append(':').append(String.format(Locale.ROOT, "%.4f", g.weight()))
              .append(":ir=").append(g.inRegion());
            if (g.hasInstallSlots()) {
                sb.append(":slots=");
                g.installSlots().stream().map(BlockPos::key).sorted().forEach(s -> sb.append(s).append(','));
            }
            if (g.boatRoute() != null) {
                BoatRouteSpec br = g.boatRoute();
                sb.append(":br=").append(br.ordered()).append(',').append(br.requireWater())
                  .append(',').append(br.allowBlockShips()).append(',').append(br.allowBoatSwap())
                  .append(',').append(br.oncePerPlayer()).append(',').append(br.routeTimeoutSeconds())
                  .append(',').append(br.minCheckpointIntervalMs())
                  .append(',').append(String.format(Locale.ROOT, "%.2f", br.maxJumpDistance()))
                  .append(',').append(String.format(Locale.ROOT, "%.2f", br.maxCorridorDeviation()))
                  .append('{');
                for (Checkpoint cp : br.checkpoints()) {
                    sb.append(cp.x()).append(',').append(cp.y()).append(',').append(cp.z()).append(',').append(cp.radius()).append(';');
                }
                sb.append('}');
            }
            if (g.voyageScope() != null) {
                VoyageScope vs = g.voyageScope();
                sb.append(":vs=").append(vs.allowBlockShips()).append(',').append(vs.requireWater())
                  .append(',').append(vs.allowBoatSwap()).append(',').append(String.format(Locale.ROOT, "%.2f", vs.maxJumpDistance()))
                  .append(',').append(vs.useRegionActiveBounds())
                  .append(',').append(vs.routeCenter() == null ? "none" : vs.routeCenter().key())
                  .append(',').append(vs.routeRadius())
                  .append(',').append(vs.minX()).append(',').append(vs.maxX())
                  .append(',').append(vs.minZ()).append(',').append(vs.maxZ())
                  .append(',').append(vs.minY()).append(',').append(vs.maxY());
            }
            sb.append(';');
        });
        sb.append(']');
    }

    static Object loadRawYaml(String yamlContent) {
        LoaderOptions opts = new LoaderOptions();
        opts.setAllowDuplicateKeys(false);
        opts.setMaxAliasesForCollections(50);
        Yaml yaml = new Yaml(new SafeConstructor(opts));
        return yaml.load(yamlContent);
    }
}
