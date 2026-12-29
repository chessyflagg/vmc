package io.wasteland.progression.later;

import io.wasteland.progression.Era2C8RouteBridge.CheckpointInput;
import io.wasteland.progression.later.LaterChapterModels.LaterRouteGeometry;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeComponent;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeKind;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeRegistration;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Pure, zero-Bukkit shared policy for the single C9-C16 runtime support (configuration syntax, strict
 * node marker physical identity allow-lists, instance actor eligibility, safe-dawn era progression and
 * low-frequency same-boat sampling). It never reads a survey file, never supplies a default site or
 * marker identity and never grants progress; every parsed value is explicit Root configuration that is
 * still re-verified against the live server on the main thread.
 */
public final class LaterSeasonPolicy {
    private LaterSeasonPolicy() {}

    public static final String WORLD = LaterChapterModels.REQUIRED_WORLD;
    public static final double MAX_COORD = 30_000_000.0;
    public static final int MAX_TEAM_MEMBERS = 64;
    public static final double NODE_MAX_INTERACTION_DISTANCE = 6.0;

    /**
     * Fixed physical marker identity allow-list. Root config may only select one of these vanilla block
     * materials for block nodes; arbitrary blocks (signs, chests, player-placed look-alikes) are refused.
     */
    public static final Set<String> NODE_MARKER_BLOCKS = Set.of(
            "LODESTONE", "CHISELED_STONE_BRICKS", "CRACKED_STONE_BRICKS", "CRYING_OBSIDIAN");

    /** Fixed physical marker entity allow-list for entity-interaction nodes. */
    public static final Set<String> NODE_MARKER_ENTITIES = Set.of(
            "ARMOR_STAND", "ITEM_FRAME", "GLOW_ITEM_FRAME");

    private static final String ID_TOKEN = "[A-Za-z0-9_.:-]{1,64}";
    private static final String REGION_TOKEN = "[A-Za-z0-9_.:{}%\\-]{1,128}";

    public record SiteSpec(
            String refId,
            String world,
            boolean explicitCoords,
            double x, double y, double z,
            String regionId,
            String npcId,
            String npcUuid) {
        public SiteSpec {
            refId = trim(refId);
            world = trim(world);
            regionId = trim(regionId);
            npcId = npcId == null || "-".equals(npcId.trim()) ? null : npcId.trim();
            npcUuid = npcUuid == null || "-".equals(npcUuid.trim()) ? null : npcUuid.trim();
        }

        public boolean hasNpc() {
            return npcId != null && npcUuid != null;
        }
    }

    public record NodeMarkerSpec(
            String siteRef,
            String nodeId,
            boolean entity,
            String markerType,
            String entityUuid,
            String world,
            double x, double y, double z) {
        public NodeMarkerSpec {
            siteRef = trim(siteRef);
            nodeId = trim(nodeId);
            markerType = trim(markerType).toUpperCase(Locale.ROOT);
            entityUuid = entityUuid == null || "-".equals(entityUuid.trim()) ? null : entityUuid.trim();
            world = trim(world);
        }

        public String key() {
            return siteRef + "|" + nodeId;
        }
    }

    public record TeamSpec(
            String goalId,
            String world,
            int x, int y, int z,
            String machineId,
            String teamId,
            UUID representative,
            Set<UUID> members) {
        public TeamSpec {
            goalId = trim(goalId);
            world = trim(world);
            machineId = trim(machineId).toUpperCase(Locale.ROOT);
            teamId = trim(teamId);
            members = members == null ? Set.of() : Set.copyOf(members);
        }
    }

    /** Strict site binding line: {@code refId|world,x,y,z|regionId|npcId|npcUuid}. "-" coords are canonical only. */
    public static SiteSpec parseSiteSpec(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] p = raw.trim().split("\\|", -1);
        if (p.length != 5) return null;
        String ref = p[0].trim();
        if (!ref.matches(REGION_TOKEN)) return null;
        String coordRaw = p[1].trim();
        boolean explicit;
        double x = 0, y = 0, z = 0;
        if ("-".equals(coordRaw)) {
            explicit = false;
        } else {
            String[] c = coordRaw.split(",", -1);
            if (c.length != 4) return null;
            String w = c[0].trim();
            if (!WORLD.equals(w)) return null;
            try {
                x = Double.parseDouble(c[1].trim());
                y = Double.parseDouble(c[2].trim());
                z = Double.parseDouble(c[3].trim());
            } catch (NumberFormatException ex) {
                return null;
            }
            if (!finite(x, y, z)) return null;
            explicit = true;
        }
        String regionId = p[2].trim();
        if (!regionId.matches(REGION_TOKEN)) return null;
        String npcId = p[3].trim();
        String npcUuid = p[4].trim();
        if ("-".equals(npcId) != "-".equals(npcUuid)) return null;
        boolean noNpc = "-".equals(npcId) && "-".equals(npcUuid);
        if (!noNpc) {
            if (!npcId.matches(ID_TOKEN)) return null;
            UUID u = parseUuid(npcUuid);
            if (u == null) return null;
            npcUuid = u.toString();
        }
        return new SiteSpec(ref, WORLD, explicit, x, y, z, regionId,
                noNpc ? null : npcId, noNpc ? null : npcUuid);
    }

    public static boolean siteConfigAcceptable(String sourceStatus, boolean explicitCoords) {
        String status = trim(sourceStatus);
        if ("TBD_FIELD_SURVEY".equals(status) || "CANDIDATE_NOT_AUTHORIZED".equals(status)) {
            return explicitCoords;
        }
        return true;
    }

    /**
     * Strict node marker line: {@code siteRef|nodeId|BLOCK|MATERIAL|-|world,x,y,z} or
     * {@code siteRef|nodeId|ENTITY|TYPE|entityUuid|world,x,y,z} (six fields: the coords field is
     * {@code world,x,y,z}). Only the fixed physical identity allow-lists are accepted; arbitrary
     * marker types/ids or missing coordinates return null.
     */
    public static NodeMarkerSpec parseNodeMarkerSpec(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] p = raw.trim().split("\\|", -1);
        if (p.length != 6) return null;
        String siteRef = p[0].trim();
        String nodeId = p[1].trim();
        String kind = p[2].trim().toUpperCase(Locale.ROOT);
        String type = p[3].trim().toUpperCase(Locale.ROOT);
        String uuidRaw = p[4].trim();
        if (!siteRef.matches(REGION_TOKEN) || !nodeId.matches("[A-Za-z0-9_.:-]{1,64}")) return null;
        String[] c = p[5].trim().split(",", -1);
        if (c.length != 4 || !WORLD.equals(c[0].trim())) return null;
        double x, y, z;
        try {
            x = Double.parseDouble(c[1].trim());
            y = Double.parseDouble(c[2].trim());
            z = Double.parseDouble(c[3].trim());
        } catch (NumberFormatException ex) {
            return null;
        }
        if (!finite(x, y, z)) return null;
        String world = c[0].trim();
        if ("BLOCK".equals(kind)) {
            if (!NODE_MARKER_BLOCKS.contains(type) || !"-".equals(uuidRaw)) return null;
            return new NodeMarkerSpec(siteRef, nodeId, false, type, null, world, x, y, z);
        }
        if ("ENTITY".equals(kind)) {
            if (!NODE_MARKER_ENTITIES.contains(type)) return null;
            UUID id = parseUuid(uuidRaw);
            if (id == null) return null;
            return new NodeMarkerSpec(siteRef, nodeId, true, type, id.toString(), world, x, y, z);
        }
        return null;
    }

    /** Strict team facility line: {@code goalId|world,x,y,z|machineId|teamId|repUuid|memberUuids}. */
    public static TeamSpec parseTeamSpec(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] p = raw.trim().split("\\|", -1);
        if (p.length != 6) return null;
        String goalId = p[0].trim();
        if (!goalId.matches("[a-z0-9_]{1,64}")) return null;
        String[] c = p[1].trim().split(",", -1);
        if (c.length != 4 || !WORLD.equals(c[0].trim())) return null;
        int x, y, z;
        try {
            x = Integer.parseInt(c[1].trim());
            y = Integer.parseInt(c[2].trim());
            z = Integer.parseInt(c[3].trim());
        } catch (NumberFormatException ex) {
            return null;
        }
        String machineId = p[2].trim().toUpperCase(Locale.ROOT);
        String teamId = p[3].trim();
        if (!machineId.matches("[A-Z0-9_]{2,64}") || !teamId.matches(ID_TOKEN)) return null;
        if ("SELF".equals(p[4].trim()) && "-".equals(p[5].trim())) {
            return new TeamSpec(goalId, WORLD, x, y, z, machineId, teamId, null, Set.of());
        }
        UUID rep = parseUuid(p[4].trim());
        if (rep == null) return null;
        String[] memberRaw = p[5].trim().split(",", -1);
        if (memberRaw.length == 0 || memberRaw.length > MAX_TEAM_MEMBERS) return null;
        LinkedHashSet<UUID> members = new LinkedHashSet<>();
        for (String m : memberRaw) {
            UUID u = parseUuid(m.trim());
            if (u == null || !members.add(u)) return null;
        }
        if (!members.contains(rep)) return null;
        return new TeamSpec(goalId, WORLD, x, y, z, machineId, teamId, rep, Set.copyOf(members));
    }

    /**
     * Strict route geometry line:
     * {@code goalId|cpX,cpY,cpZ,radius;...|minX,maxX,minZ,maxZ,minY,maxY|centerX,centerY,centerZ|discover,active,safe}.
     */
    public static LaterRouteGeometry parseRouteSpec(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] p = raw.trim().split("\\|", -1);
        if (p.length != 5) return null;
        if (!p[0].trim().matches("[a-z0-9_]{1,64}")) return null;
        try {
            String[] cpRaw = p[1].trim().split(";", -1);
            if (cpRaw.length < 2 || cpRaw.length > 64) return null;
            List<CheckpointInput> cps = new ArrayList<>();
            for (String cp : cpRaw) {
                String[] v = cp.trim().split(",", -1);
                if (v.length != 4) return null;
                int cx = Integer.parseInt(v[0].trim());
                int cy = Integer.parseInt(v[1].trim());
                int cz = Integer.parseInt(v[2].trim());
                int r = Integer.parseInt(v[3].trim());
                if (r <= 0) return null;
                cps.add(new CheckpointInput(cx, cy, cz, r));
            }
            String[] bounds = p[2].trim().split(",", -1);
            String[] center = p[3].trim().split(",", -1);
            String[] radii = p[4].trim().split(",", -1);
            if (bounds.length != 6 || center.length != 3 || radii.length != 3) return null;
            int minX = Integer.parseInt(bounds[0].trim());
            int maxX = Integer.parseInt(bounds[1].trim());
            int minZ = Integer.parseInt(bounds[2].trim());
            int maxZ = Integer.parseInt(bounds[3].trim());
            int minY = Integer.parseInt(bounds[4].trim());
            int maxY = Integer.parseInt(bounds[5].trim());
            int centerX = Integer.parseInt(center[0].trim());
            int centerY = Integer.parseInt(center[1].trim());
            int centerZ = Integer.parseInt(center[2].trim());
            int discover = Integer.parseInt(radii[0].trim());
            int active = Integer.parseInt(radii[1].trim());
            int safe = Integer.parseInt(radii[2].trim());
            return new LaterRouteGeometry(cps, minX, maxX, minZ, maxZ, minY, maxY,
                    centerX, centerY, centerZ, discover, active, safe);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Strict C10/C13 window registration line:
     * {@code world|siteRef|goalId|ownerUuid|ROLE:SLIMEFUN_ID:x,y,z;...}. The resulting registration is
     * validated by {@link LaterNativeProofPolicy#validateRegistration(NativeRegistration)}.
     */
    public static NativeRegistration parseWindowRegistration(NativeKind kind, String raw) {
        if (kind == null || raw == null || raw.isBlank()) return null;
        String[] p = raw.trim().split("\\|", -1);
        if (p.length != 5) return null;
        String world = p[0].trim();
        String siteRef = p[1].trim();
        String goalId = p[2].trim();
        UUID owner = parseUuid(p[3].trim());
        boolean self = "SELF".equals(p[3].trim());
        if (!WORLD.equals(world) || (!self && owner == null) || !siteRef.matches(REGION_TOKEN)) return null;
        List<NativeComponent> components = new ArrayList<>();
        for (String rawComp : p[4].trim().split(";", -1)) {
            String comp = rawComp.trim();
            if (comp.isEmpty()) continue;
            String[] c = comp.split(":", -1);
            if (c.length != 3) return null;
            String[] xyz = c[2].trim().split(",", -1);
            if (xyz.length != 3) return null;
            try {
                components.add(new NativeComponent(c[0].trim(), c[1].trim(),
                        Integer.parseInt(xyz[0].trim()), Integer.parseInt(xyz[1].trim()),
                        Integer.parseInt(xyz[2].trim())));
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        NativeRegistration reg = new NativeRegistration(kind, goalId, world, siteRef, owner, components);
        return (self ? LaterNativeProofPolicy.validateTemplate(reg)
                : LaterNativeProofPolicy.validateRegistration(reg)).allowed() ? reg : null;
    }

    /** Production keys never fall back to QA configuration. */
    public static String configKey(String qaKey, boolean production) {
        if (!qaKey.startsWith("qa-later-")) throw new IllegalArgumentException("not a later config key");
        return production ? "season-production-later-" + qaKey.substring("qa-later-".length()) : qaKey;
    }

    public static boolean productionSiteIdentity(String ref, String npcId, UUID npcUuid) {
        if (syntheticToken(ref) || syntheticToken(npcId)) return false;
        UUID idAsUuid = parseUuid(npcId);
        if (idAsUuid != null && (!SeasonActorPolicy.productionRealPlayers().allowsSharedContributionIdentity(idAsUuid)
                || idAsUuid.toString().startsWith("00000000-"))) return false;
        return npcUuid == null || (SeasonActorPolicy.productionRealPlayers().allowsSharedContributionIdentity(npcUuid)
                && !npcUuid.toString().startsWith("00000000-")
                && !npcUuid.toString().matches("000000(?:09|1[0-6])-0000-4000-8000-[0-9]{12}"));
    }

    private static boolean syntheticToken(String id) {
        if (id == null) return false;
        String s = id.toUpperCase(Locale.ROOT);
        return s.startsWith("QA") || s.endsWith("-QA") || s.endsWith("_QA")
                || s.contains("-QA-") || s.contains("_QA_") || s.contains("SYNTHETIC") || s.contains("TEST_ONLY");
    }

    /** Registration readiness is NOT native restoration/defense readiness. No discovery/load prerequisite. */
    public static boolean registeredSiteReady(io.wasteland.progression.api.RegionSnapshot r,
                                              String id, String world, boolean protectedCore) {
        if (r == null || !r.id().equals(id) || !r.world().equals(world) || !r.publicVisible()
                || r.operationalState() != io.wasteland.progression.api.RegionOperationalState.ACTIVE
                || !"NONE".equals(r.transitionState()) || !protectedCore) return false;
        return ("VERIFIED".equals(r.verificationState()) && r.verifiedReady())
                || ("WAITING_UNLOADED".equals(r.verificationState()) && !r.verifiedReady());
    }

    public static boolean registeredFinishCurrent(boolean sameRegistration, long registeredAt,
                                                   long observedAt, long now) {
        return sameRegistration && registeredAt > 0 && observedAt > registeredAt
                && now >= observedAt && now - observedAt <= 5_000L;
    }

    /** A null configured owner means self-service; a fixed QA owner can only start for themselves. */
    public static boolean mayStartWindow(UUID configuredOwner, UUID initiator,
                                          boolean occupied, boolean eligible) {
        return eligible && initiator != null && !occupied
                && (configuredOwner == null || configuredOwner.equals(initiator));
    }

    // ------------------------------------------------------------------ shared pure runtime decisions

    /** Real player eligibility for ordinary actors: non-OP, online, alive, survival, right world, policy allow. */
    public static boolean actorEligible(SeasonActorPolicy policy, UUID uuid, boolean isOp, boolean online,
                                        boolean dead, boolean survival, String playerWorld, String requiredWorld) {
        if (policy == null || uuid == null || isOp || !online || dead || !survival) return false;
        if (playerWorld == null || requiredWorld == null || !requiredWorld.equals(playerWorld)) return false;
        return policy.allowsPlayerAction(uuid, isOp);
    }

    /** Direct node interaction check: fixed marker identity + player proximity + natural-walk/no-teleport. */
    public static boolean nodeInteractionAllowed(boolean directInteraction, boolean markerIdentityVerified,
                                                 boolean naturalWalkObserved, boolean teleportOrReconnectShortcut,
                                                 boolean chunkLoaded, double playerToMarkerDistance) {
        return directInteraction && markerIdentityVerified && naturalWalkObserved
                && !teleportOrReconnectShortcut && chunkLoaded
                && Double.isFinite(playerToMarkerDistance)
                && playerToMarkerDistance >= 0.0 && playerToMarkerDistance <= NODE_MAX_INTERACTION_DISTANCE;
    }

    public enum EraAdvanceAction {
        /** Nothing to do (blocked/reconciliation needed/not ready). */
        NONE,
        /** All four chapters of the current era are completed: request the next era/difficulty. */
        REQUEST,
        /** A request exists: apply + confirm real difficulty only at safe dawn with no active lease. */
        APPLY,
        /** Era IV / C16 complete: finale reached, never add a fifth era or difficulty. */
        FINAL_ERA_NO_ADVANCE,
        /** Request/apply prerequisites are not met yet; retry later without side effects. */
        WAIT
    }

    /**
     * Single safe-dawn era advance state machine. Era indices are 0..3 (four eras); reaching/completing
     * C16 at era 3 always returns FINAL_ERA_NO_ADVANCE, so no fifth era/difficulty can ever be requested.
     */
    public static EraAdvanceAction eraAdvanceAction(int currentEra, boolean eraReadyToAdvance,
                                                    EraTransitionState state, boolean safeDawn,
                                                    boolean activeActivityLease, boolean finalChapterCompleted) {
        if (currentEra >= 3 || finalChapterCompleted) return EraAdvanceAction.FINAL_ERA_NO_ADVANCE;
        if (state == null) return EraAdvanceAction.NONE;
        if (state == EraTransitionState.REQUESTED) {
            return (safeDawn && !activeActivityLease) ? EraAdvanceAction.APPLY : EraAdvanceAction.WAIT;
        }
        if (state != EraTransitionState.NONE) return EraAdvanceAction.NONE;
        if (!eraReadyToAdvance) return EraAdvanceAction.NONE;
        return EraAdvanceAction.REQUEST;
    }

    /** Low-frequency same-boat sampling is allowed only for an eligible actor in the right world/boat/water. */
    public static boolean boatSampleEligible(boolean actorEligible, boolean sameWorld, boolean inBoat,
                                             boolean inRealWater, boolean sampleGoalOpen) {
        return actorEligible && sameWorld && inBoat && inRealWater && sampleGoalOpen;
    }

    /** Chapter opening requires the exact era/difficulty, native difficulty proof and completed prior chapter. */
    public static boolean chapterOpenAllowed(int expectedEra, int ledgerEra, int ledgerDifficulty,
                                             boolean nativeDifficultyHealthy, boolean priorCompleted) {
        return expectedEra >= 0 && expectedEra <= 3 && expectedEra == ledgerEra
                && ledgerDifficulty == expectedEra && nativeDifficultyHealthy && priorCompleted;
    }

    public static boolean windowOwnerEligible(SeasonActorPolicy policy, UUID uuid, boolean isOp, boolean online,
                                              boolean dead, boolean survival, String playerWorld) {
        return actorEligible(policy, uuid, isOp, online, dead, survival, playerWorld, WORLD);
    }

    public static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            String t = raw.trim();
            UUID u = UUID.fromString(t);
            return u.toString().equals(t) ? u : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean finite(double x, double y, double z) {
        return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
                && Math.abs(x) <= MAX_COORD && Math.abs(y) <= MAX_COORD && Math.abs(z) <= MAX_COORD;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
