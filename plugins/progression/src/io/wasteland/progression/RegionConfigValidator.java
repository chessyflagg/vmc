package io.wasteland.progression;

import io.wasteland.progression.RegionPlan.*;
import io.wasteland.progression.api.RegionState;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.bukkit.Material;

/**
 * Full schema & contract validator for regions.yml.
 * Can be invoked at plugin startup OR offline as a standalone CLI by P1-B authors and reviewers:
 *   java -cp <jar>:<deps> io.wasteland.progression.RegionConfigValidator <path-to-regions.yml> [--strict-warnings]
 */
public final class RegionConfigValidator {
    public record ValidationResult(boolean valid, List<String> errors, List<String> warnings, RegionPlan plan) {}

    private static final String ID_REGEX = "[a-z0-9_]{1,48}";
    private static final String TOKEN_REGEX = "[A-Za-z0-9_-]{1,64}";

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: RegionConfigValidator <regions.yml> [--strict-warnings]");
            System.exit(2);
        }
        Path file = Path.of(args[0]);
        boolean strictWarnings = args.length >= 2 && "--strict-warnings".equals(args[1]);
        if (!Files.isRegularFile(file)) {
            System.err.println("ERROR: File not found: " + file);
            System.exit(1);
        }
        String content = Files.readString(file, StandardCharsets.UTF_8);
        ValidationResult res = validate(content);
        System.out.println("Validated: " + file.toAbsolutePath());
        for (String w : res.warnings()) System.out.println("WARN:  " + w);
        for (String e : res.errors()) System.err.println("ERROR: " + e);
        if (!res.valid() || (strictWarnings && !res.warnings().isEmpty())) {
            System.err.println("VALIDATION FAILED (" + res.errors().size() + " errors, " + res.warnings().size() + " warnings)");
            System.exit(1);
        }
        RegionPlan p = res.plan();
        System.out.println("VALIDATION PASSED: schema=" + p.schema + ", enabled=" + p.enabled
                + ", defaultWorld=" + p.defaultWorld + ", retentionDays=" + p.dailySupplyRetentionDays
                + ", regions=" + p.regions.size());
        for (RegionDef r : p.regions) {
            System.out.println("  - region=" + r.id() + " title=\"" + r.title()
                    + "\" invGoals=" + r.investigating().goals().size()
                    + " repGoals=" + r.repairing().goals().size()
                    + " anchors=" + r.managedAnchors().size()
                    + " fingerprint=" + r.fingerprint());
        }
    }

    public static ValidationResult validate(Path file) {
        try {
            if (file == null || !Files.isRegularFile(file)) {
                return new ValidationResult(false, List.of("regions.yml does not exist: " + file), List.of(), null);
            }
            return validate(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception ex) {
            return new ValidationResult(false, List.of("Failed to read regions.yml: " + ex.getMessage()), List.of(), null);
        }
    }

    public static ValidationResult validate(String yamlContent) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (yamlContent == null || yamlContent.isBlank()) {
            return new ValidationResult(false, List.of("regions.yml is empty"), List.of(), null);
        }
        Object raw;
        try {
            raw = RegionPlan.loadRawYaml(yamlContent);
        } catch (Exception ex) {
            return new ValidationResult(false, List.of("YAML syntax error: " + ex.getMessage()), List.of(), null);
        }
        if (!(raw instanceof Map<?, ?> rootRaw)) {
            return new ValidationResult(false, List.of("Root YAML document must be a mapping"), List.of(), null);
        }
        Map<String, Object> root = toStringMap(rootRaw, "root", errors);

        int schema = reqInt(root, "schema", "root", errors, -1);
        if (schema != RegionPlan.CURRENT_SCHEMA) {
            errors.add("root.schema must equal " + RegionPlan.CURRENT_SCHEMA + " (found " + schema + ")");
        }
        boolean enabled = optBool(root, "enabled", "root", false, errors);
        String defaultWorld = optString(root, "world", "root", "wasteland", errors);
        if (defaultWorld.isBlank() || !defaultWorld.matches("[A-Za-z0-9_-]{1,64}")) {
            errors.add("root.world invalid: " + defaultWorld);
        }
        int scanTicks = optInt(root, "discovery_scan_ticks", "root", RegionPlan.DEFAULT_SCAN_TICKS, errors);
        if (scanTicks < 20 || scanTicks > 1200) {
            errors.add("root.discovery_scan_ticks must be in [20, 1200], found " + scanTicks);
        }
        int retentionDays = optInt(root, "daily_supply_retention_days", "root",
                RegionPlan.DEFAULT_DAILY_SUPPLY_RETENTION_DAYS, errors);
        if (retentionDays < RegionPlan.MIN_DAILY_SUPPLY_RETENTION_DAYS || retentionDays > RegionPlan.MAX_DAILY_SUPPLY_RETENTION_DAYS) {
            errors.add("root.daily_supply_retention_days must be in [" + RegionPlan.MIN_DAILY_SUPPLY_RETENTION_DAYS
                    + ", " + RegionPlan.MAX_DAILY_SUPPLY_RETENTION_DAYS + "], found " + retentionDays);
        }

        List<RegionDef> regionDefs = new ArrayList<>();
        Map<String, String> coreChunkOwner = new HashMap<>();
        Map<String, String> anchorPosOwner = new HashMap<>();
        Map<String, String> installSlotOwner = new HashMap<>();

        Object regionsObj = root.get("regions");
        if (regionsObj == null) {
            if (enabled) warnings.add("root.enabled is true but root.regions is empty");
        } else if (!(regionsObj instanceof Map<?, ?> regionsMapRaw)) {
            errors.add("root.regions must be a mapping");
        } else {
            Map<String, Object> regionsMap = toStringMap(regionsMapRaw, "regions", errors);
            if (enabled && regionsMap.isEmpty()) {
                warnings.add("root.enabled is true but no regions are configured");
            }
            for (var entry : regionsMap.entrySet()) {
                String regionId = entry.getKey();
                String path = "regions." + regionId;
                if (!regionId.matches(ID_REGEX)) {
                    errors.add(path + ": region id must match " + ID_REGEX);
                    continue;
                }
                if (!(entry.getValue() instanceof Map<?, ?> rMapRaw)) {
                    errors.add(path + ": must be a mapping");
                    continue;
                }
                RegionDef def = parseRegion(regionId, toStringMap(rMapRaw, path, errors), defaultWorld,
                        coreChunkOwner, anchorPosOwner, installSlotOwner, errors, warnings);
                if (def != null) regionDefs.add(def);
            }
        }

        // Cross-region checks: install_slots must not overlap managed_anchors or readonly_preserved_blocks
        for (RegionDef r : regionDefs) {
            String w = r.bounds().world();
            for (BlockPos ro : r.bounds().readonlyPreservedBlocks()) {
                String k = w + ":" + ro.key();
                if (anchorPosOwner.containsKey(k)) {
                    errors.add("regions." + r.id() + ".bounds.readonly_preserved_blocks (" + ro.key()
                            + ") overlaps managed anchor " + anchorPosOwner.get(k));
                }
                if (installSlotOwner.containsKey(k)) {
                    errors.add("regions." + r.id() + ".bounds.readonly_preserved_blocks (" + ro.key()
                            + ") overlaps sfplace install_slot " + installSlotOwner.get(k));
                }
            }
            for (RegionGoal g : r.allGoals()) {
                for (BlockPos slot : g.installSlots()) {
                    String k = w + ":" + slot.key();
                    if (anchorPosOwner.containsKey(k)) {
                        errors.add("regions." + r.id() + ".goals." + g.key() + ".install_slots (" + slot.key()
                                + ") overlaps managed anchor " + anchorPosOwner.get(k));
                    }
                }
            }
        }

        // Cross-region validation: prerequisite references exist and form an acyclic DAG
        Set<String> knownIds = new HashSet<>();
        for (RegionDef r : regionDefs) knownIds.add(r.id());
        Map<String, Set<String>> deps = new HashMap<>();
        for (RegionDef r : regionDefs) {
            Set<String> rDeps = new LinkedHashSet<>();
            checkRegionRefs("regions." + r.id() + ".prerequisites.required_regions", r.id(), r.prerequisites().requiredRegions(), knownIds, rDeps, errors);
            checkRegionRefs("regions." + r.id() + ".stages.investigating.prerequisites.required_regions", r.id(), r.investigating().prerequisites().requiredRegions(), knownIds, rDeps, errors);
            checkRegionRefs("regions." + r.id() + ".stages.repairing.prerequisites.required_regions", r.id(), r.repairing().prerequisites().requiredRegions(), knownIds, rDeps, errors);
            deps.put(r.id(), rDeps);
        }
        detectCycles(deps, errors);

        if (!errors.isEmpty()) {
            return new ValidationResult(false, List.copyOf(errors), List.copyOf(warnings), null);
        }
        RegionPlan plan = new RegionPlan(schema, enabled, defaultWorld, scanTicks, retentionDays, regionDefs);
        return new ValidationResult(true, List.of(), List.copyOf(warnings), plan);
    }

    private static RegionDef parseRegion(
            String id,
            Map<String, Object> map,
            String defaultWorld,
            Map<String, String> coreChunkOwner,
            Map<String, String> anchorPosOwner,
            Map<String, String> installSlotOwner,
            List<String> errors,
            List<String> warnings) {
        String p = "regions." + id;
        String title = reqNonBlankString(map, "title", p, 48, errors);
        boolean publicVisible = optBool(map, "public", p, true, errors);
        boolean hideUntilDiscovered = optBool(map, "hide_until_discovered", p, true, errors);

        Map<RegionState, String> summaries = new EnumMap<>(RegionState.class);
        if (map.containsKey("summary") && map.get("summary") != null) {
            if (map.get("summary") instanceof Map<?, ?> sRaw) {
                Map<String, Object> sm = toStringMap(sRaw, p + ".summary", errors);
                for (var e : sm.entrySet()) {
                    RegionState st = parseState(e.getKey(), p + ".summary", errors);
                    if (st != null && e.getValue() != null) {
                        String txt = String.valueOf(e.getValue()).trim();
                        if (txt.length() > 160) errors.add(p + ".summary." + e.getKey() + " exceeds 160 chars");
                        else summaries.put(st, txt);
                    }
                }
            } else {
                errors.add(p + ".summary must be a mapping");
            }
        }

        Prerequisites prereqs = parsePrerequisites(map.get("prerequisites"), p + ".prerequisites", errors);
        Bounds bounds = parseBounds(id, map.get("bounds"), p + ".bounds", defaultWorld, coreChunkOwner, errors);
        TransitionPolicy policy = parseTransitionPolicy(map.get("transition_policy"), p + ".transition_policy", errors);

        Map<String, Object> stagesMap = reqMap(map, "stages", p, errors);
        Set<String> allRegionGoalKeys = new HashSet<>();
        StageSpec investigating = parseStage(id, bounds, RegionState.INVESTIGATING,
                stagesMap == null ? null : stagesMap.get("investigating"),
                p + ".stages.investigating", allRegionGoalKeys, installSlotOwner, errors, warnings);
        StageSpec repairing = parseStage(id, bounds, RegionState.REPAIRING,
                stagesMap == null ? null : stagesMap.get("repairing"),
                p + ".stages.repairing", allRegionGoalKeys, installSlotOwner, errors, warnings);

        if (investigating != null && repairing != null && repairing.prerequisites().minEra() < investigating.prerequisites().minEra()) {
            errors.add(p + ".stages.repairing.prerequisites.min_era cannot be lower than investigating.min_era");
        }

        HonorSpec honors = parseHonors(map.get("honors"), p + ".honors", errors);
        StoryReplaySpec replay = parseStoryReplay(map.get("story_replay"), p + ".story_replay", errors);
        List<ManagedAnchor> anchors = parseAnchors(id, bounds == null ? defaultWorld : bounds.world(),
                map.get("managed_anchors"), p + ".managed_anchors", anchorPosOwner, errors, warnings);
        List<NpcBinding> npcs = parseNpcs(map.get("npcs"), p + ".npcs", errors);
        RestoredFeatures restored = parseRestoredFeatures(map.get("restored_features"), p + ".restored_features", errors, warnings);

        if (bounds == null || investigating == null || repairing == null) return null;
        String fp = RegionPlan.computeRegionFingerprint(
                id, publicVisible, hideUntilDiscovered, prereqs, bounds, policy,
                investigating, repairing, honors, replay, anchors, npcs, restored);
        return new RegionDef(
                id, title, publicVisible, hideUntilDiscovered, Collections.unmodifiableMap(summaries),
                prereqs, bounds, policy, investigating, repairing, honors, replay,
                List.copyOf(anchors), List.copyOf(npcs), restored, fp
        );
    }

    private static Prerequisites parsePrerequisites(Object raw, String path, List<String> errors) {
        if (raw == null) return Prerequisites.NONE;
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " must be a mapping");
            return Prerequisites.NONE;
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);
        int minEra = optInt(m, "min_era", path, 0, errors);
        if (minEra < 0 || minEra > 3) errors.add(path + ".min_era must be in [0, 3], found " + minEra);

        List<Integer> chapters = new ArrayList<>();
        Object chObj = m.get("required_chapters");
        if (chObj != null) {
            if (!(chObj instanceof List<?> list)) errors.add(path + ".required_chapters must be a list");
            else for (Object item : list) {
                int cid = asInt(item, path + ".required_chapters", errors, -1);
                if (cid < 1 || cid > 16) errors.add(path + ".required_chapters chapter id must be in [1, 16]: " + cid);
                else if (!chapters.contains(cid)) chapters.add(cid);
            }
        }

        List<String> reqRegions = new ArrayList<>();
        Object rrObj = m.get("required_regions");
        if (rrObj != null) {
            if (!(rrObj instanceof List<?> list)) errors.add(path + ".required_regions must be a list");
            else for (Object item : list) {
                String rid = String.valueOf(item).trim();
                if (!rid.matches(ID_REGEX)) errors.add(path + ".required_regions invalid region id: " + rid);
                else if (!reqRegions.contains(rid)) reqRegions.add(rid);
            }
        }
        return new Prerequisites(minEra, List.copyOf(chapters), List.copyOf(reqRegions));
    }

    private static Bounds parseBounds(
            String regionId, Object raw, String path, String defaultWorld,
            Map<String, String> coreChunkOwner, List<String> errors) {
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " is required and must be a mapping");
            return null;
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);
        String world = optString(m, "world", path, defaultWorld, errors);
        if (world.isBlank() || !world.matches(TOKEN_REGEX)) errors.add(path + ".world invalid: " + world);
        BlockPos center = parseBlockPos(m.get("center"), path + ".center", errors);
        int discoverRadius = optInt(m, "discover_radius", path, 24, errors);
        int activeRadius = optInt(m, "active_radius", path, 48, errors);
        int safeRadius = optInt(m, "safe_radius", path, 0, errors);
        boolean allowRegionDonation = optBool(m, "allow_region_donation", path, true, errors);

        if (discoverRadius < 4 || discoverRadius > 128) errors.add(path + ".discover_radius must be in [4, 128]");
        if (activeRadius < 8 || activeRadius > 256) errors.add(path + ".active_radius must be in [8, 256]");
        if (safeRadius < 0 || safeRadius > 64) errors.add(path + ".safe_radius must be in [0, 64]");
        if (safeRadius > activeRadius) errors.add(path + ".safe_radius cannot exceed active_radius");

        List<ChunkPos> coreChunks = new ArrayList<>();
        Object ccObj = m.get("protected_core_chunks");
        if (ccObj != null) {
            if (!(ccObj instanceof List<?> list)) {
                errors.add(path + ".protected_core_chunks must be a list of [cx, cz]");
            } else {
                if (list.size() > 9) errors.add(path + ".protected_core_chunks exceeds maximum 9 minimal core chunks");
                for (int i = 0; i < list.size(); i++) {
                    Object el = list.get(i);
                    if (!(el instanceof List<?> pair) || pair.size() != 2) {
                        errors.add(path + ".protected_core_chunks[" + i + "] must be [cx, cz]");
                        continue;
                    }
                    int cx = asInt(pair.get(0), path + ".protected_core_chunks[" + i + "][0]", errors, 0);
                    int cz = asInt(pair.get(1), path + ".protected_core_chunks[" + i + "][1]", errors, 0);
                    ChunkPos cp = new ChunkPos(cx, cz);
                    String globalKey = world + ":" + cp.key();
                    String prevOwner = coreChunkOwner.putIfAbsent(globalKey, regionId);
                    if (prevOwner != null && !prevOwner.equals(regionId)) {
                        errors.add(path + ".protected_core_chunks[" + i + "] chunk (" + cx + "," + cz + ") overlaps region " + prevOwner);
                    }
                    if (!coreChunks.contains(cp)) coreChunks.add(cp);
                }
            }
        }

        List<BlockPos> preserved = new ArrayList<>();
        Object pbObj = m.get("readonly_preserved_blocks");
        if (pbObj != null) {
            if (!(pbObj instanceof List<?> list)) {
                errors.add(path + ".readonly_preserved_blocks must be a list of [x, y, z]");
            } else {
                for (int i = 0; i < list.size(); i++) {
                    BlockPos bp = parseBlockPos(list.get(i), path + ".readonly_preserved_blocks[" + i + "]", errors);
                    if (bp != null && !preserved.contains(bp)) preserved.add(bp);
                }
            }
        }

        if (center == null) return null;
        return new Bounds(world, center, discoverRadius, activeRadius, safeRadius, allowRegionDonation,
                List.copyOf(coreChunks), List.copyOf(preserved));
    }

    private static TransitionPolicy parseTransitionPolicy(Object raw, String path, List<String> errors) {
        if (raw == null) return TransitionPolicy.DEFAULT;
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " must be a mapping");
            return TransitionPolicy.DEFAULT;
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);
        TransitionMode inv = parseTransitionMode(m.get("to_investigating"), TransitionMode.IMMEDIATE, path + ".to_investigating", errors);
        TransitionMode rep = parseTransitionMode(m.get("to_repairing"), TransitionMode.IMMEDIATE, path + ".to_repairing", errors);
        TransitionMode res = parseTransitionMode(m.get("to_restored"), TransitionMode.SAFE_DAWN, path + ".to_restored", errors);
        return new TransitionPolicy(inv, rep, res);
    }

    private static TransitionMode parseTransitionMode(Object raw, TransitionMode fallback, String path, List<String> errors) {
        if (raw == null) return fallback;
        String s = String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        try {
            return TransitionMode.valueOf(s);
        } catch (IllegalArgumentException ex) {
            errors.add(path + " must be IMMEDIATE or SAFE_DAWN, found: " + raw);
            return fallback;
        }
    }

    private static StageSpec parseStage(
            String regionId,
            Bounds bounds,
            RegionState stage,
            Object raw,
            String path,
            Set<String> allRegionGoalKeys,
            Map<String, String> installSlotOwner,
            List<String> errors,
            List<String> warnings) {
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " is required and must be a mapping");
            return null;
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);
        Prerequisites prereqs = parsePrerequisites(m.get("prerequisites"), path + ".prerequisites", errors);
        double minScore = optDouble(m, "min_score", path, 1.0, errors);
        if (minScore < 0.0 || minScore > 10_000.0) {
            errors.add(path + ".min_score must be in [0, 10000]");
        }

        Map<String, Object> goalsRaw = reqMap(m, "goals", path, errors);
        List<RegionGoal> goals = new ArrayList<>();
        Map<String, RegionGoal> byKey = new LinkedHashMap<>();
        double maxPossibleScore = 0.0;
        if (goalsRaw != null) {
            if (goalsRaw.isEmpty()) errors.add(path + ".goals must define at least 1 goal");
            for (var entry : goalsRaw.entrySet()) {
                String gKey = entry.getKey();
                String gp = path + ".goals." + gKey;
                if (!gKey.matches(ID_REGEX)) {
                    errors.add(gp + ": goal key must match " + ID_REGEX);
                    continue;
                }
                if (!allRegionGoalKeys.add(gKey)) {
                    errors.add(gp + ": duplicate goal key within region");
                    continue;
                }
                if (!(entry.getValue() instanceof Map<?, ?> gmRaw)) {
                    errors.add(gp + " must be a mapping");
                    continue;
                }
                RegionGoal g = parseGoal(regionId, bounds, gKey, toStringMap(gmRaw, gp, errors), gp,
                        installSlotOwner, errors, warnings);
                if (g != null) {
                    goals.add(g);
                    byKey.put(g.key(), g);
                    maxPossibleScore += g.weight() * g.target();
                }
            }
        }
        if (minScore > maxPossibleScore + 1e-6 && !goals.isEmpty()) {
            errors.add(path + ".min_score (" + minScore + ") exceeds total achievable stage score (" + maxPossibleScore + ")");
        }
        if (stage == RegionState.REPAIRING && prereqs.minEra() < 1) {
            warnings.add(path + ".prerequisites.min_era is " + prereqs.minEra() + " (recommended >= 1 for Era II repair gating)");
        }

        RewardBundle reward = parseRewardBundle(m.get("milestone_reward"), path + ".milestone_reward", errors);
        return new StageSpec(stage, prereqs, minScore, List.copyOf(goals), Collections.unmodifiableMap(byKey), reward);
    }

    private static RegionGoal parseGoal(
            String regionId,
            Bounds bounds,
            String key,
            Map<String, Object> m,
            String path,
            Map<String, String> installSlotOwner,
            List<String> errors,
            List<String> warnings) {
        String title = reqNonBlankString(m, "title", path, 64, errors);
        String kind = reqNonBlankString(m, "kind", path, 32, errors).toLowerCase(Locale.ROOT);
        int target = reqInt(m, "target", path, errors, 0);
        double weight = optDouble(m, "weight", path, 1.0, errors);
        boolean inRegion = optBool(m, "in_region", path, false, errors);
        String arg = optString(m, "arg", path, "", errors).trim();

        if (!RegionPlan.VALID_GOAL_KINDS.contains(kind)) {
            errors.add(path + ".kind invalid: " + kind + " (allowed: " + RegionPlan.VALID_GOAL_KINDS + ")");
            return null;
        }
        if (target < 1 || target > RegionPlan.MAX_GOAL_TARGET) {
            errors.add(path + ".target must be in [1, " + RegionPlan.MAX_GOAL_TARGET + "]");
        }
        if (!Double.isFinite(weight) || weight <= 0.0 || weight > 1000.0) {
            errors.add(path + ".weight must be finite and in (0, 1000]");
        }

        List<BlockPos> installSlots = List.of();
        BoatRouteSpec boatRoute = null;
        VoyageScope voyageScope = null;
        switch (kind) {
            case "visit" -> {
                String[] parts = arg.split(",");
                if (parts.length != 4) {
                    errors.add(path + ".arg for visit must be 'x,y,z,radius'");
                } else {
                    try {
                        for (int i = 0; i < 3; i++) Integer.parseInt(parts[i].trim());
                        int rad = Integer.parseInt(parts[3].trim());
                        if (rad < 1 || rad > 64) errors.add(path + ".arg visit radius must be in [1, 64]");
                    } catch (NumberFormatException ex) {
                        errors.add(path + ".arg visit coordinates must be integers: " + arg);
                    }
                }
            }
            case "kill" -> {
                if (!RegionPlan.VALID_KILL_ARGS.contains(arg)) {
                    errors.add(path + ".arg for kill invalid: " + arg);
                }
            }
            case "donate" -> {
                if (!arg.equals("_PLANKS")) {
                    if (!RegionPlan.isKnownMaterial(arg) || RegionPlan.isAirMaterial(arg)) {
                        errors.add(path + ".arg for donate must be a valid vanilla non-air Material: " + arg);
                    } else {
                        arg = Material.matchMaterial(arg).name();
                    }
                }
            }
            case "sf" -> {
                if (arg.isBlank() || !arg.matches("[A-Z0-9_]{2,64}")) {
                    errors.add(path + ".arg for sf must be a Slimefun item ID matching [A-Z0-9_]{2,64}: " + arg);
                }
            }
            case "sfplace" -> {
                if (arg.isBlank()) {
                    errors.add(path + ".arg for sfplace must be a comma-separated list of Slimefun machine IDs");
                } else {
                    for (String sfId : arg.split(",")) {
                        String trimmed = sfId.trim();
                        if (!trimmed.matches("[A-Z0-9_]{2,64}")) {
                            errors.add(path + ".arg contains invalid Slimefun machine ID: " + trimmed);
                        }
                    }
                }
                Object slotsObj = m.get("install_slots");
                if (slotsObj != null) {
                    if (!(slotsObj instanceof List<?> list) || list.isEmpty()) {
                        errors.add(path + ".install_slots must be a non-empty list of [x, y, z] coordinates");
                    } else {
                        if (list.size() > 32) errors.add(path + ".install_slots exceeds max 32 slots");
                        List<BlockPos> parsedSlots = new ArrayList<>();
                        Set<String> seenSlot = new HashSet<>();
                        String w = bounds == null ? "" : bounds.world();
                        for (int i = 0; i < list.size(); i++) {
                            BlockPos bp = parseBlockPos(list.get(i), path + ".install_slots[" + i + "]", errors);
                            if (bp == null) continue;
                            if (!seenSlot.add(bp.key())) {
                                errors.add(path + ".install_slots[" + i + "] duplicates slot " + bp.key());
                                continue;
                            }
                            if (bounds != null && inRegion && !bounds.inActiveRadius(w, bp.x() + 0.5, bp.y(), bp.z() + 0.5)) {
                                errors.add(path + ".install_slots[" + i + "] (" + bp.key() + ") lies outside region active_radius");
                            }
                            String globalSlotKey = w + ":" + bp.key();
                            String prev = installSlotOwner.putIfAbsent(globalSlotKey, regionId + "." + key);
                            if (prev != null) {
                                errors.add(path + ".install_slots[" + i + "] (" + bp.key() + ") overlaps sfplace slot " + prev);
                            }
                            parsedSlots.add(bp);
                        }
                        if (parsedSlots.size() < target) {
                            errors.add(path + ".install_slots count (" + parsedSlots.size() + ") cannot be smaller than target (" + target + ")");
                        }
                        installSlots = List.copyOf(parsedSlots);
                    }
                }
            }
            case "voyage" -> {
                if (arg.isBlank()) arg = "boat";
                if (!Set.of("boat", "any_vessel").contains(arg)) {
                    errors.add(path + ".arg for voyage must be 'boat' or 'any_vessel'");
                }
                voyageScope = parseVoyageScope(m, arg, inRegion, path, errors, warnings);
                if (voyageScope != null && voyageScope.useRegionActiveBounds()) {
                    inRegion = true;
                }
            }
            case "boat_route" -> {
                boatRoute = parseBoatRoute(m, path, errors, warnings);
                if (arg.isBlank()) arg = "checkpoints:" + (boatRoute == null ? 0 : boatRoute.checkpoints().size());
            }
        }
        return new RegionGoal(key, title, kind, arg, target, weight, inRegion, installSlots, boatRoute, voyageScope);
    }

    private static VoyageScope parseVoyageScope(
            Map<String, Object> m, String arg, boolean inRegionFlag,
            String path, List<String> errors, List<String> warnings) {
        boolean allowBlockShips = "any_vessel".equals(arg);
        if (m.containsKey("allow_blockships") && m.get("allow_blockships") != null) {
            boolean explicit = optBool(m, "allow_blockships", path, allowBlockShips, errors);
            if ("boat".equals(arg) && explicit) {
                errors.add(path + ".allow_blockships cannot be true when arg='boat' (vanilla boats only)");
            }
            allowBlockShips = explicit;
        }
        if (allowBlockShips) {
            warnings.add(path + ": voyage allows BlockShips; vanilla boat ('boat') is preferred for reliability");
        }
        boolean requireWater = optBool(m, "require_water", path, true, errors);
        boolean allowBoatSwap = optBool(m, "allow_boat_swap", path, false, errors);
        double maxJump = optDouble(m, "max_jump_distance", path, 48.0, errors);
        if (maxJump < 8.0 || maxJump > 256.0) {
            errors.add(path + ".max_jump_distance must be in [8, 256]");
        }

        BlockPos routeCenter = null;
        int routeRadius = 0;
        if (m.containsKey("route_center") || m.containsKey("route_radius")) {
            routeCenter = parseBlockPos(m.get("route_center"), path + ".route_center", errors);
            routeRadius = reqInt(m, "route_radius", path, errors, 0);
            if (routeRadius < 16 || routeRadius > 512) {
                errors.add(path + ".route_radius must be in [16, 512]");
            }
        }

        Integer minX = null, maxX = null, minZ = null, maxZ = null, minY = null, maxY = null;
        if (m.get("route_bounds") != null) {
            String bp = path + ".route_bounds";
            if (!(m.get("route_bounds") instanceof Map<?, ?> rbRaw)) {
                errors.add(bp + " must be a mapping {min_x, max_x, min_z, max_z}");
            } else {
                Map<String, Object> rb = toStringMap(rbRaw, bp, errors);
                minX = reqInt(rb, "min_x", bp, errors, 0);
                maxX = reqInt(rb, "max_x", bp, errors, 0);
                minZ = reqInt(rb, "min_z", bp, errors, 0);
                maxZ = reqInt(rb, "max_z", bp, errors, 0);
                if (rb.get("min_y") != null) minY = asInt(rb.get("min_y"), bp + ".min_y", errors, -64);
                if (rb.get("max_y") != null) maxY = asInt(rb.get("max_y"), bp + ".max_y", errors, 320);
                if (minX >= maxX) errors.add(bp + ".min_x must be < max_x");
                if (minZ >= maxZ) errors.add(bp + ".min_z must be < max_z");
                if ((long) maxX - (long) minX > RegionPlan.MAX_VOYAGE_BOUNDS_SPAN) {
                    errors.add(bp + " X span exceeds max supply route span " + RegionPlan.MAX_VOYAGE_BOUNDS_SPAN);
                }
                if ((long) maxZ - (long) minZ > RegionPlan.MAX_VOYAGE_BOUNDS_SPAN) {
                    errors.add(bp + " Z span exceeds max supply route span " + RegionPlan.MAX_VOYAGE_BOUNDS_SPAN);
                }
                if (minY != null && maxY != null && minY > maxY) {
                    errors.add(bp + ".min_y cannot exceed max_y");
                }
            }
        }

        boolean hasExplicitScope = (routeCenter != null && routeRadius > 0) || (minX != null && maxX != null && minZ != null && maxZ != null);
        boolean useRegionActive = false;
        if (!hasExplicitScope) {
            if (m.containsKey("in_region") && !inRegionFlag) {
                errors.add(path + ": voyage goal must specify route_bounds, route_center+route_radius, or in_region: true (arbitrary-world voyage scoring is forbidden)");
            } else {
                useRegionActive = true;
            }
        }
        return new VoyageScope(allowBlockShips, requireWater, allowBoatSwap, maxJump,
                useRegionActive, routeCenter, routeRadius, minX, maxX, minZ, maxZ, minY, maxY);
    }

    private static BoatRouteSpec parseBoatRoute(Map<String, Object> m, String path, List<String> errors, List<String> warnings) {
        Object cpRaw = m.get("checkpoints");
        List<Checkpoint> checkpoints = new ArrayList<>();
        if (!(cpRaw instanceof List<?> list) || list.size() < 2) {
            errors.add(path + ".checkpoints must be a list of at least 2 [x, y, z, radius] waypoints");
        } else {
            if (list.size() > 16) errors.add(path + ".checkpoints exceeds max 16 waypoints");
            for (int i = 0; i < list.size(); i++) {
                Object el = list.get(i);
                if (!(el instanceof List<?> arr) || arr.size() != 4) {
                    errors.add(path + ".checkpoints[" + i + "] must be [x, y, z, radius]");
                    continue;
                }
                int x = asInt(arr.get(0), path + ".checkpoints[" + i + "][0]", errors, 0);
                int y = asInt(arr.get(1), path + ".checkpoints[" + i + "][1]", errors, 0);
                int z = asInt(arr.get(2), path + ".checkpoints[" + i + "][2]", errors, 0);
                int r = asInt(arr.get(3), path + ".checkpoints[" + i + "][3]", errors, 0);
                if (y < -64 || y > 320) errors.add(path + ".checkpoints[" + i + "] y out of world bounds");
                if (r < 2 || r > 48) errors.add(path + ".checkpoints[" + i + "] radius must be in [2, 48]");
                checkpoints.add(new Checkpoint(x, y, z, r));
            }
            for (int i = 1; i < checkpoints.size(); i++) {
                Checkpoint prev = checkpoints.get(i - 1);
                Checkpoint cur = checkpoints.get(i);
                double dist = prev.horizontalDistanceTo(cur);
                if (dist <= Math.max(prev.radius(), cur.radius())) {
                    errors.add(path + ".checkpoints[" + i + "] is too close to previous checkpoint (must be separated by > max radius to prevent instant double-trigger)");
                }
            }
        }
        boolean ordered = optBool(m, "ordered", path, true, errors);
        boolean requireWater = optBool(m, "require_water", path, true, errors);
        // Priority to real vanilla boats: allow_blockships defaults to false!
        boolean allowBlockShips = optBool(m, "allow_blockships", path, false, errors);
        boolean allowBoatSwap = optBool(m, "allow_boat_swap", path, false, errors);
        boolean oncePerPlayer = optBool(m, "once_per_player", path, true, errors);
        int timeoutSec = optInt(m, "route_timeout_seconds", path, 600, errors);
        long minIntervalMs = optLong(m, "min_checkpoint_interval_ms", path, 2000L, errors);
        double maxJump = optDouble(m, "max_jump_distance", path, 48.0, errors);
        double maxCorridorDeviation = optDouble(m, "max_corridor_deviation", path, RegionPlan.DEFAULT_CORRIDOR_DEVIATION, errors);

        if (!ordered) errors.add(path + ".ordered must be true for controlled checkpoint routes");
        if (allowBlockShips) {
            warnings.add(path + ".allow_blockships is true; vanilla Boat (allow_blockships: false) is strongly preferred");
        }
        if (timeoutSec < 30 || timeoutSec > 3600) errors.add(path + ".route_timeout_seconds must be in [30, 3600]");
        if (minIntervalMs < 0 || minIntervalMs > 60_000L) errors.add(path + ".min_checkpoint_interval_ms must be in [0, 60000]");
        if (maxJump < 8.0 || maxJump > 256.0) errors.add(path + ".max_jump_distance must be in [8, 256]");
        if (maxCorridorDeviation < 12.0 || maxCorridorDeviation > 256.0) {
            errors.add(path + ".max_corridor_deviation must be in [12, 256]");
        }

        return new BoatRouteSpec(List.copyOf(checkpoints), ordered, requireWater, allowBlockShips,
                allowBoatSwap, oncePerPlayer, timeoutSec, minIntervalMs, maxJump, maxCorridorDeviation);
    }

    private static RewardBundle parseRewardBundle(Object raw, String path, List<String> errors) {
        if (raw == null) return RewardBundle.EMPTY;
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " must be a mapping");
            return RewardBundle.EMPTY;
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);

        for (String forbidden : List.of("currency", "money", "eco", "commands", "command", "research_unlock", "unlock_research", "sf_items", "random_loot", "loot_table")) {
            if (m.containsKey(forbidden) && m.get(forbidden) != null) {
                errors.add(path + "." + forbidden + " is forbidden by P1 reward contract (no currency/commands/OP gear/research bypass)");
            }
        }

        List<DeterministicItemReward> detItems = new ArrayList<>();
        List<DisplayBannerReward> banners = new ArrayList<>();
        String social = optString(m, "social_announcement", path, "", errors).trim();
        if (social.length() > 140) errors.add(path + ".social_announcement exceeds 140 chars");

        List<String> functionalTags = new ArrayList<>();
        if (m.get("functional_tags") != null) {
            if (m.get("functional_tags") instanceof List<?> list) {
                for (Object o : list) {
                    String tag = String.valueOf(o).trim();
                    if (!tag.matches(TOKEN_REGEX)) errors.add(path + ".functional_tags invalid tag: " + tag);
                    else functionalTags.add(tag);
                }
            } else {
                errors.add(path + ".functional_tags must be a list");
            }
        }

        parseRewardItemList(m.get("deterministic_items"), path + ".deterministic_items", false, detItems, banners, errors);
        parseRewardItemList(m.get("display_items"), path + ".display_items", true, detItems, banners, errors);
        parseRewardItemList(m.get("items"), path + ".items", false, detItems, banners, errors);

        if (detItems.size() + banners.size() > 6) {
            errors.add(path + " exceeds maximum 6 reward item stacks");
        }
        return new RewardBundle(List.copyOf(detItems), List.copyOf(banners), social, List.copyOf(functionalTags));
    }

    private static void parseRewardItemList(
            Object raw, String path, boolean displayOnly,
            List<DeterministicItemReward> detOut, List<DisplayBannerReward> bannerOut, List<String> errors) {
        if (raw == null) return;
        if (!(raw instanceof List<?> list)) {
            errors.add(path + " must be a list");
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            String ip = path + "[" + i + "]";
            if (!(list.get(i) instanceof Map<?, ?> imRaw)) {
                errors.add(ip + " must be a mapping");
                continue;
            }
            Map<String, Object> im = toStringMap(imRaw, ip, errors);
            String type = optString(im, "type", ip, displayOnly ? "BANNER" : "VANILLA", errors).trim().toUpperCase(Locale.ROOT);
            if (RegionPlan.FORBIDDEN_REWARD_TYPES.contains(type)) {
                errors.add(ip + ".type=" + type + " is forbidden by P1 reward contract");
                continue;
            }
            if (im.containsKey("enchants") || im.containsKey("enchantments") || im.containsKey("attributes") || im.containsKey("nbt")) {
                errors.add(ip + " custom enchants/attributes/nbt are forbidden in P1 rewards");
                continue;
            }
            if (type.equals("VANILLA")) {
                if (displayOnly) {
                    errors.add(ip + " display_items only accepts BANNER display souvenirs");
                    continue;
                }
                String mat = reqNonBlankString(im, "id", ip, 64, errors).toUpperCase(Locale.ROOT);
                int amount = reqInt(im, "amount", ip, errors, 0);
                if (!RegionPlan.isKnownMaterial(mat) || RegionPlan.isAirMaterial(mat)) {
                    errors.add(ip + ".id unknown or air Material: " + mat);
                } else if (RegionPlan.isForbiddenRewardMaterial(mat)) {
                    errors.add(ip + ".id material " + mat + " is forbidden (OP/restricted gear)");
                }
                if (amount < 1 || amount > RegionPlan.MAX_REWARD_STACK_AMOUNT) {
                    errors.add(ip + ".amount must be in [1, " + RegionPlan.MAX_REWARD_STACK_AMOUNT + "]");
                }
                if (RegionPlan.isKnownMaterial(mat)) {
                    detOut.add(new DeterministicItemReward(Material.matchMaterial(mat).name(), Math.max(1, amount)));
                }
            } else if (type.equals("BANNER")) {
                String mat = optString(im, "material", ip, "WHITE_BANNER", errors).trim().toUpperCase(Locale.ROOT);
                if (!RegionPlan.isValidBannerMaterial(mat)) {
                    errors.add(ip + ".material must be a standing *_BANNER material: " + mat);
                }
                String name = reqNonBlankString(im, "name", ip, 48, errors);
                List<String> lore = parseStringList(im.get("lore"), ip + ".lore", 4, 64, errors);
                List<BannerPatternSpec> patterns = parseBannerPatterns(im.get("patterns"), ip + ".patterns", errors);
                if (RegionPlan.isValidBannerMaterial(mat)) {
                    bannerOut.add(new DisplayBannerReward(Material.matchMaterial(mat).name(), name, lore, patterns));
                }
            } else {
                errors.add(ip + ".type unsupported: " + type + " (allowed: VANILLA, BANNER)");
            }
        }
    }

    private static HonorSpec parseHonors(Object raw, String path, List<String> errors) {
        if (raw == null) return HonorSpec.DEFAULT;
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " must be a mapping");
            return HonorSpec.DEFAULT;
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);
        double minScore = optDouble(m, "distinguished_min_score", path, 40.0, errors);
        int minGoals = optInt(m, "distinguished_min_goals", path, 2, errors);
        int maxCount = optInt(m, "distinguished_max_count", path, 3, errors);
        String tag = optString(m, "distinguished_title_tag", path, "", errors).trim();
        if (minScore < 1.0 || minScore > 10_000.0) errors.add(path + ".distinguished_min_score must be in [1, 10000]");
        if (minGoals < 1 || minGoals > 20) errors.add(path + ".distinguished_min_goals must be in [1, 20]");
        if (maxCount < 1 || maxCount > 10) errors.add(path + ".distinguished_max_count must be in [1, 10]");
        if (tag.length() > 32) errors.add(path + ".distinguished_title_tag exceeds 32 chars");
        RewardBundle reward = parseRewardBundle(m.get("distinguished_reward"), path + ".distinguished_reward", errors);
        return new HonorSpec(minScore, minGoals, maxCount, tag, reward);
    }

    private static StoryReplaySpec parseStoryReplay(Object raw, String path, List<String> errors) {
        if (raw == null) return StoryReplaySpec.DISABLED;
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " must be a mapping");
            return StoryReplaySpec.DISABLED;
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);
        boolean enabled = optBool(m, "enabled", path, false, errors);
        if (!enabled) return StoryReplaySpec.DISABLED;
        String title = reqNonBlankString(m, "title", path, 48, errors);
        List<String> lines = parseStringList(m.get("summary_lines"), path + ".summary_lines", 8, 120, errors);
        if (lines.isEmpty()) errors.add(path + ".summary_lines must contain at least 1 line when enabled");
        List<String> quests = parseStringList(m.get("linked_personal_quests"), path + ".linked_personal_quests", 6, 48, errors);
        for (String qid : quests) {
            if (!qid.matches(TOKEN_REGEX)) errors.add(path + ".linked_personal_quests invalid quest id: " + qid);
        }
        return new StoryReplaySpec(true, title, lines, quests);
    }

    private static List<ManagedAnchor> parseAnchors(
            String regionId, String world, Object raw, String path,
            Map<String, String> anchorPosOwner, List<String> errors, List<String> warnings) {
        if (raw == null) return List.of();
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " must be a mapping");
            return List.of();
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);
        if (m.size() > 32) errors.add(path + " exceeds maximum 32 registered anchors per region");
        List<ManagedAnchor> out = new ArrayList<>();
        for (var entry : m.entrySet()) {
            String aid = entry.getKey();
            String ap = path + "." + aid;
            if (!aid.matches(ID_REGEX)) {
                errors.add(ap + ": anchor id must match " + ID_REGEX);
                continue;
            }
            if (!(entry.getValue() instanceof Map<?, ?> amRaw)) {
                errors.add(ap + " must be a mapping");
                continue;
            }
            Map<String, Object> am = toStringMap(amRaw, ap, errors);
            AnchorKind kind = parseEnum(am.get("kind"), AnchorKind.class, AnchorKind.LIGHT, ap + ".kind", errors);
            AnchorSeverity severity = parseEnum(am.get("severity"), AnchorSeverity.class, AnchorSeverity.DECORATIVE, ap + ".severity", errors);
            BlockPos pos = parseBlockPos(am.get("pos"), ap + ".pos", errors);
            if (pos != null) {
                String globalPosKey = world + ":" + pos.key();
                String prevOwner = anchorPosOwner.putIfAbsent(globalPosKey, regionId + "." + aid);
                if (prevOwner != null) {
                    errors.add(ap + ".pos (" + pos.key() + ") duplicates anchor " + prevOwner);
                }
            }

            List<BlockStateMatcher> expectedBefore = new ArrayList<>();
            Object ebRaw = am.get("expected_before");
            if (!(ebRaw instanceof List<?> ebList) || ebList.isEmpty()) {
                errors.add(ap + ".expected_before must be a non-empty list of allowed pre-states");
            } else {
                for (int i = 0; i < ebList.size(); i++) {
                    try {
                        BlockStateMatcher bsm = RegionPlan.parseBlockStateMatcher(String.valueOf(ebList.get(i)));
                        if (kind != AnchorKind.MARKER_ONLY && RegionPlan.isUnsupportedTileMaterial(bsm.material())) {
                            errors.add(ap + ".expected_before[" + i + "]: unsupported TileState material '" + bsm.material()
                                    + "' cannot be reliably restored and is forbidden for automatic modification");
                            continue;
                        }
                        if (severity == AnchorSeverity.CRITICAL && kind != AnchorKind.MARKER_ONLY
                                && RegionPlan.requiresExplicitBlockDataForCritical(bsm.material())
                                && bsm.requiredProperties().isEmpty()) {
                            errors.add(ap + ".expected_before[" + i + "]: CRITICAL anchor pre-state '" + bsm.material()
                                    + "' must declare explicit BlockData properties (e.g. " + bsm.material() + "[...])");
                            continue;
                        }
                        expectedBefore.add(bsm);
                    } catch (IllegalArgumentException ex) {
                        errors.add(ap + ".expected_before[" + i + "]: " + ex.getMessage());
                    }
                }
            }

            Map<RegionState, AnchorStateSpec> states = new EnumMap<>(RegionState.class);
            if (kind != AnchorKind.MARKER_ONLY) {
                Map<String, Object> stMap = reqMap(am, "states", ap, errors);
                if (stMap != null) {
                    if (stMap.isEmpty()) errors.add(ap + ".states must specify at least one RegionState");
                    for (var se : stMap.entrySet()) {
                        RegionState st = parseState(se.getKey(), ap + ".states", errors);
                        if (st == null) continue;
                        if (!(se.getValue() instanceof Map<?, ?> svRaw)) {
                            errors.add(ap + ".states." + se.getKey() + " must be a mapping");
                            continue;
                        }
                        AnchorStateSpec spec = parseAnchorStateSpec(kind, toStringMap(svRaw, ap + ".states." + se.getKey(), errors),
                                ap + ".states." + se.getKey(), errors);
                        if (spec != null) states.put(st, spec);
                    }
                }
            }

            if (pos != null && !expectedBefore.isEmpty()) {
                // Prevent first-boot UNDISCOVERED mismatch (Blocker A): if an anchor declares states.UNDISCOVERED,
                // every expected_before matcher must already match that UNDISCOVERED state; otherwise omit
                // states.UNDISCOVERED so the real pre-existing world baseline is preserved with zero pre-writes.
                AnchorStateSpec undiscSpec = states.get(RegionState.UNDISCOVERED);
                if (undiscSpec != null) {
                    boolean anyContradiction = expectedBefore.stream()
                            .anyMatch(bm -> !bm.matchesExact(undiscSpec.material(), undiscSpec.toBlockDataString()));
                    if (anyContradiction) {
                        String msg = ap + ".states.UNDISCOVERED (" + undiscSpec.toBlockDataString()
                                + ") contradicts expected_before; omit states.UNDISCOVERED to preserve the real initial world baseline without pre-writes";
                        if (severity == AnchorSeverity.CRITICAL) {
                            errors.add(msg);
                        } else {
                            warnings.add(msg);
                        }
                    }
                }
                out.add(new ManagedAnchor(aid, kind, severity, pos, List.copyOf(expectedBefore), Collections.unmodifiableMap(states)));
            }
        }
        return out;
    }

    private static AnchorStateSpec parseAnchorStateSpec(AnchorKind kind, Map<String, Object> m, String path, List<String> errors) {
        String matRaw = reqNonBlankString(m, "material", path, 64, errors).toUpperCase(Locale.ROOT);
        if (!RegionPlan.isKnownMaterial(matRaw)) {
            errors.add(path + ".material unknown Material: " + matRaw);
            return null;
        }
        String mat = Material.matchMaterial(matRaw).name();
        if (RegionPlan.isUnsupportedTileMaterial(mat)) {
            errors.add(path + ".material forbidden unsupported TileState block: " + mat);
        }

        Map<String, String> bdProps = new LinkedHashMap<>();
        if (m.containsKey("lit") && m.get("lit") != null) {
            boolean lit = optBool(m, "lit", path, false, errors);
            bdProps.put("lit", Boolean.toString(lit));
        }
        if (m.get("block_data") != null) {
            if (m.get("block_data") instanceof Map<?, ?> bdRaw) {
                for (var e : toStringMap(bdRaw, path + ".block_data", errors).entrySet()) {
                    String k = e.getKey().trim().toLowerCase(Locale.ROOT);
                    String v = String.valueOf(e.getValue()).trim().toLowerCase(Locale.ROOT);
                    if (!k.matches("[a-z0-9_]{1,32}") || !v.matches("[a-z0-9_]{1,32}")) {
                        errors.add(path + ".block_data invalid entry " + k + "=" + v);
                    } else {
                        bdProps.put(k, v);
                    }
                }
            } else {
                errors.add(path + ".block_data must be a key-value mapping");
            }
        }

        List<BannerPatternSpec> patterns = parseBannerPatterns(m.get("patterns"), path + ".patterns", errors);
        List<String> signLines = parseStringList(m.get("lines"), path + ".lines", 4, 32, errors);
        if (kind == AnchorKind.BANNER && !RegionPlan.isAirMaterial(mat) && !mat.endsWith("_BANNER")) {
            errors.add(path + ".material for BANNER anchor must be AIR or *_BANNER: " + mat);
        }
        if (kind == AnchorKind.SIGN && !RegionPlan.isAirMaterial(mat) && (!mat.endsWith("_SIGN") || mat.endsWith("_HANGING_SIGN"))) {
            errors.add(path + ".material for SIGN anchor must be AIR or standing/wall *_SIGN: " + mat);
        }
        if (kind != AnchorKind.BANNER && mat.endsWith("_BANNER")) {
            errors.add(path + ".material *_BANNER requires anchor kind BANNER");
        }
        if (kind != AnchorKind.SIGN && mat.endsWith("_SIGN")) {
            errors.add(path + ".material *_SIGN requires anchor kind SIGN");
        }
        return new AnchorStateSpec(mat, Collections.unmodifiableMap(bdProps), patterns, signLines);
    }

    private static List<NpcBinding> parseNpcs(Object raw, String path, List<String> errors) {
        if (raw == null) return List.of();
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " must be a mapping");
            return List.of();
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);
        List<NpcBinding> out = new ArrayList<>();
        for (var entry : m.entrySet()) {
            String npcName = entry.getKey();
            String np = path + "." + npcName;
            if (!npcName.matches(TOKEN_REGEX)) {
                errors.add(np + ": invalid NPC name token");
                continue;
            }
            if (!(entry.getValue() instanceof Map<?, ?> nmRaw)) {
                errors.add(np + " must be a mapping");
                continue;
            }
            Map<String, Object> nm = toStringMap(nmRaw, np, errors);
            Map<RegionState, String> names = new EnumMap<>(RegionState.class);
            if (nm.get("display_name") instanceof Map<?, ?> dnRaw) {
                for (var e : toStringMap(dnRaw, np + ".display_name", errors).entrySet()) {
                    RegionState st = parseState(e.getKey(), np + ".display_name", errors);
                    if (st != null && e.getValue() != null) {
                        String val = String.valueOf(e.getValue()).trim();
                        if (val.length() > 96) errors.add(np + ".display_name." + e.getKey() + " exceeds 96 chars");
                        else names.put(st, val);
                    }
                }
            }
            Map<RegionState, List<String>> dialogues = new EnumMap<>(RegionState.class);
            if (nm.get("dialogue") instanceof Map<?, ?> dlgRaw) {
                for (var e : toStringMap(dlgRaw, np + ".dialogue", errors).entrySet()) {
                    RegionState st = parseState(e.getKey(), np + ".dialogue", errors);
                    if (st != null) {
                        dialogues.put(st, parseStringList(e.getValue(), np + ".dialogue." + e.getKey(), 6, 160, errors));
                    }
                }
            }
            boolean openMenu = optBool(nm, "open_menu_on_click", np, true, errors);
            boolean glowRestored = optBool(nm, "glowing_on_restored", np, false, errors);
            out.add(new NpcBinding(npcName, Collections.unmodifiableMap(names), Collections.unmodifiableMap(dialogues), openMenu, glowRestored));
        }
        return out;
    }

    private static RestoredFeatures parseRestoredFeatures(Object raw, String path, List<String> errors, List<String> warnings) {
        if (raw == null) return RestoredFeatures.DEFAULT;
        if (!(raw instanceof Map<?, ?> mRaw)) {
            errors.add(path + " must be a mapping");
            return RestoredFeatures.DEFAULT;
        }
        Map<String, Object> m = toStringMap(mRaw, path, errors);
        boolean safeZone = optBool(m, "safe_zone_suppress_normal_spawns", path, false, errors);

        DailySupplySpec daily = DailySupplySpec.DISABLED;
        if (m.get("daily_supply") != null) {
            String dp = path + ".daily_supply";
            if (!(m.get("daily_supply") instanceof Map<?, ?> dRaw)) {
                errors.add(dp + " must be a mapping");
            } else {
                Map<String, Object> dm = toStringMap(dRaw, dp, errors);
                boolean en = optBool(dm, "enabled", dp, false, errors);
                List<DeterministicItemReward> items = new ArrayList<>();
                if (en) {
                    Object listObj = dm.get("items");
                    if (!(listObj instanceof List<?> list) || list.isEmpty()) {
                        errors.add(dp + ".items must be non-empty when daily_supply.enabled is true");
                    } else {
                        if (list.size() > RegionPlan.MAX_DAILY_SUPPLY_STACKS) {
                            errors.add(dp + ".items exceeds max " + RegionPlan.MAX_DAILY_SUPPLY_STACKS + " stacks");
                        }
                        int total = 0;
                        for (int i = 0; i < list.size(); i++) {
                            String ip = dp + ".items[" + i + "]";
                            if (!(list.get(i) instanceof Map<?, ?> imRaw)) {
                                errors.add(ip + " must be a mapping");
                                continue;
                            }
                            Map<String, Object> im = toStringMap(imRaw, ip, errors);
                            String type = optString(im, "type", ip, "VANILLA", errors).trim().toUpperCase(Locale.ROOT);
                            if (!type.equals("VANILLA")) {
                                errors.add(ip + ".type for daily_supply must be VANILLA (found " + type + ")");
                                continue;
                            }
                            String mat = reqNonBlankString(im, "id", ip, 64, errors).toUpperCase(Locale.ROOT);
                            int amt = reqInt(im, "amount", ip, errors, 0);
                            if (!RegionPlan.DAILY_SUPPLY_ALLOWED_MATERIALS.contains(mat)) {
                                errors.add(ip + ".id=" + mat + " is not in low-tier daily_supply whitelist " + RegionPlan.DAILY_SUPPLY_ALLOWED_MATERIALS);
                            }
                            if (amt < 1 || amt > RegionPlan.MAX_DAILY_SUPPLY_TOTAL_ITEMS) {
                                errors.add(ip + ".amount must be in [1, " + RegionPlan.MAX_DAILY_SUPPLY_TOTAL_ITEMS + "]");
                            }
                            total += Math.max(0, amt);
                            if (RegionPlan.isKnownMaterial(mat)) {
                                items.add(new DeterministicItemReward(Material.matchMaterial(mat).name(), Math.max(1, amt)));
                            }
                        }
                        if (total > RegionPlan.MAX_DAILY_SUPPLY_TOTAL_ITEMS) {
                            errors.add(dp + " total item count (" + total + ") exceeds low-volume daily cap (" + RegionPlan.MAX_DAILY_SUPPLY_TOTAL_ITEMS + ")");
                        }
                    }
                }
                daily = new DailySupplySpec(en, List.copyOf(items));
            }
        }

        AirdropPadSpec pad = AirdropPadSpec.DISABLED;
        if (m.get("airdrop_landing_pad") != null) {
            String ap = path + ".airdrop_landing_pad";
            if (!(m.get("airdrop_landing_pad") instanceof Map<?, ?> aRaw)) {
                errors.add(ap + " must be a mapping");
            } else {
                Map<String, Object> am = toStringMap(aRaw, ap, errors);
                boolean en = optBool(am, "enabled", ap, false, errors);
                BlockPos pos = en ? parseBlockPos(am.get("pos"), ap + ".pos", errors) : null;
                pad = new AirdropPadSpec(en, pos);
                if (en) warnings.add(ap + " enabled: reserved interface (no auto-spawn in P1-A; requires future/isolated verification)");
            }
        }

        BlueMapMarkerSpec bm = BlueMapMarkerSpec.DISABLED;
        if (m.get("bluemap_marker") != null) {
            String bp = path + ".bluemap_marker";
            if (!(m.get("bluemap_marker") instanceof Map<?, ?> bRaw)) {
                errors.add(bp + " must be a mapping");
            } else {
                Map<String, Object> bmm = toStringMap(bRaw, bp, errors);
                boolean en = optBool(bmm, "enabled", bp, false, errors);
                String setId = optString(bmm, "set_id", bp, "wasteland_regions", errors);
                String setLabel = optString(bmm, "set_label", bp, "废土复兴区域", errors);
                String pubSum = optString(bmm, "public_summary_restored", bp, "", errors);
                if (!setId.matches(TOKEN_REGEX)) errors.add(bp + ".set_id invalid");
                if (setLabel.length() > 48) errors.add(bp + ".set_label exceeds 48 chars");
                if (pubSum.length() > 160) errors.add(bp + ".public_summary_restored exceeds 160 chars");
                bm = new BlueMapMarkerSpec(en, setId, setLabel, pubSum);
            }
        }

        return new RestoredFeatures(safeZone, daily, pad, bm);
    }

    private static List<BannerPatternSpec> parseBannerPatterns(Object raw, String path, List<String> errors) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            errors.add(path + " must be a list of PATTERN:COLOR strings");
            return List.of();
        }
        if (list.size() > 6) errors.add(path + " exceeds vanilla survival max 6 banner patterns");
        List<BannerPatternSpec> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            String s = String.valueOf(list.get(i)).trim();
            String[] parts = s.split(":", -1);
            if (parts.length != 2) {
                errors.add(path + "[" + i + "] must be PATTERN:COLOR, found: " + s);
                continue;
            }
            String pt = parts[0].trim().toUpperCase(Locale.ROOT);
            String col = parts[1].trim().toUpperCase(Locale.ROOT);
            if (!RegionPlan.VALID_BANNER_PATTERNS.contains(pt)) errors.add(path + "[" + i + "] unknown PatternType: " + pt);
            if (!RegionPlan.isValidDyeColor(col)) errors.add(path + "[" + i + "] unknown DyeColor: " + col);
            out.add(new BannerPatternSpec(pt, col));
        }
        return List.copyOf(out);
    }

    private static void checkRegionRefs(String path, String selfId, List<String> refs, Set<String> known, Set<String> outDeps, List<String> errors) {
        for (String r : refs) {
            if (r.equals(selfId)) errors.add(path + ": region cannot depend on itself (" + selfId + ")");
            else if (!known.contains(r)) errors.add(path + ": unknown prerequisite region '" + r + "'");
            else outDeps.add(r);
        }
    }

    private static void detectCycles(Map<String, Set<String>> deps, List<String> errors) {
        Map<String, Integer> color = new HashMap<>();
        for (String node : deps.keySet()) {
            if (color.getOrDefault(node, 0) == 0) {
                dfsCycle(node, deps, color, new ArrayList<>(), errors);
            }
        }
    }

    private static void dfsCycle(String u, Map<String, Set<String>> deps, Map<String, Integer> color, List<String> stack, List<String> errors) {
        color.put(u, 1);
        stack.add(u);
        for (String v : deps.getOrDefault(u, Set.of())) {
            int c = color.getOrDefault(v, 0);
            if (c == 1) {
                errors.add("Cyclic region prerequisites detected involving " + u + " -> " + v);
            } else if (c == 0) {
                dfsCycle(v, deps, color, stack, errors);
            }
        }
        stack.remove(stack.size() - 1);
        color.put(u, 2);
    }

    private static RegionState parseState(String raw, String path, List<String> errors) {
        if (raw == null) return null;
        try {
            return RegionState.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            errors.add(path + ": unknown RegionState '" + raw + "'");
            return null;
        }
    }

    private static <E extends Enum<E>> E parseEnum(Object raw, Class<E> cls, E fallback, String path, List<String> errors) {
        if (raw == null) return fallback;
        try {
            return Enum.valueOf(cls, String.valueOf(raw).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            errors.add(path + ": invalid value '" + raw + "' (expected one of " + Arrays.toString(cls.getEnumConstants()) + ")");
            return fallback;
        }
    }

    private static BlockPos parseBlockPos(Object raw, String path, List<String> errors) {
        if (!(raw instanceof List<?> list) || list.size() != 3) {
            errors.add(path + " must be [x, y, z]");
            return null;
        }
        int x = asInt(list.get(0), path + "[0]", errors, 0);
        int y = asInt(list.get(1), path + "[1]", errors, 0);
        int z = asInt(list.get(2), path + "[2]", errors, 0);
        if (y < -64 || y > 320) errors.add(path + " y coordinate out of range [-64, 320]: " + y);
        return new BlockPos(x, y, z);
    }

    private static Map<String, Object> toStringMap(Map<?, ?> raw, String path, List<String> errors) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : raw.entrySet()) {
            if (e.getKey() == null) {
                errors.add(path + " contains null key");
                continue;
            }
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private static Map<String, Object> reqMap(Map<String, Object> m, String key, String path, List<String> errors) {
        Object v = m.get(key);
        if (!(v instanceof Map<?, ?> raw)) {
            errors.add(path + "." + key + " is required and must be a mapping");
            return null;
        }
        return toStringMap(raw, path + "." + key, errors);
    }

    private static String reqNonBlankString(Map<String, Object> m, String key, String path, int maxLen, List<String> errors) {
        Object v = m.get(key);
        if (v == null || String.valueOf(v).isBlank()) {
            errors.add(path + "." + key + " is required and cannot be blank");
            return "";
        }
        String s = String.valueOf(v).trim();
        if (s.length() > maxLen) errors.add(path + "." + key + " exceeds max length " + maxLen);
        if (containsControlChar(s)) errors.add(path + "." + key + " contains illegal control characters");
        return s;
    }

    private static String optString(Map<String, Object> m, String key, String path, String def, List<String> errors) {
        Object v = m.get(key);
        if (v == null) return def;
        String s = String.valueOf(v);
        if (containsControlChar(s)) errors.add(path + "." + key + " contains illegal control characters");
        return s;
    }

    private static List<String> parseStringList(Object raw, String path, int maxItems, int maxLen, List<String> errors) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            errors.add(path + " must be a list of strings");
            return List.of();
        }
        if (list.size() > maxItems) errors.add(path + " exceeds max " + maxItems + " entries");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < Math.min(list.size(), maxItems); i++) {
            String s = String.valueOf(list.get(i)).trim();
            if (s.length() > maxLen) errors.add(path + "[" + i + "] exceeds max length " + maxLen);
            if (containsControlChar(s)) errors.add(path + "[" + i + "] contains control chars");
            out.add(s);
        }
        return List.copyOf(out);
    }

    private static int reqInt(Map<String, Object> m, String key, String path, List<String> errors, int fallback) {
        if (!m.containsKey(key) || m.get(key) == null) {
            errors.add(path + "." + key + " is required");
            return fallback;
        }
        return asInt(m.get(key), path + "." + key, errors, fallback);
    }

    private static int optInt(Map<String, Object> m, String key, String path, int def, List<String> errors) {
        Object v = m.get(key);
        if (v == null) return def;
        return asInt(v, path + "." + key, errors, def);
    }

    private static long optLong(Map<String, Object> m, String key, String path, long def, List<String> errors) {
        Object v = m.get(key);
        if (v == null) return def;
        if (v instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() == n.longValue()) {
            return n.longValue();
        }
        errors.add(path + "." + key + " must be an integer, found: " + v);
        return def;
    }

    private static double optDouble(Map<String, Object> m, String key, String path, double def, List<String> errors) {
        Object v = m.get(key);
        if (v == null) return def;
        if (v instanceof Number n && Double.isFinite(n.doubleValue())) return n.doubleValue();
        errors.add(path + "." + key + " must be a finite number, found: " + v);
        return def;
    }

    private static boolean optBool(Map<String, Object> m, String key, String path, boolean def, List<String> errors) {
        Object v = m.get(key);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        errors.add(path + "." + key + " must be a boolean, found: " + v);
        return def;
    }

    private static int asInt(Object v, String path, List<String> errors, int fallback) {
        if (v instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() == n.intValue()) {
            return n.intValue();
        }
        errors.add(path + " must be an integer, found: " + v);
        return fallback;
    }

    private static boolean containsControlChar(String s) {
        return s.codePoints().anyMatch(c -> c < 32 || (c >= 127 && c <= 159));
    }
}
