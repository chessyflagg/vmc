package io.wasteland.progression;

import de.oliver.fancynpcs.api.FancyNpcsPlugin;
import de.oliver.fancynpcs.api.Npc;
import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;
import io.wasteland.progression.era3.Era3C9RecipePolicy;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.later.LaterChapterModels;
import io.wasteland.progression.later.LaterChapterEngine;
import io.wasteland.progression.later.LaterChapterModels.LaterContent;
import io.wasteland.progression.later.LaterChapterModels.LaterGoal;
import io.wasteland.progression.later.LaterChapterModels.LaterRouteGeometry;
import io.wasteland.progression.later.LaterChapterModels.LaterSite;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeKind;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeRegistration;
import io.wasteland.progression.later.LaterSeasonPolicy;
import io.wasteland.progression.later.LaterSeasonPolicy.NodeMarkerSpec;
import io.wasteland.progression.later.LaterSeasonPolicy.SiteSpec;
import io.wasteland.progression.later.LaterSeasonPolicy.TeamSpec;
import io.wasteland.progression.later.LaterSiteFixture;
import io.wasteland.progression.later.LaterSiteFixture.Binding;
import io.wasteland.progression.season.SeasonDefensePolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Narrow plugin-native helper for the single C9-C16 shared runtime. It reads ONE set of explicit Root
 * configuration values and verifies them against the live main-thread world: real FancyNpcs persistent
 * UUIDs, real registered public protected-core regions and fixed physical node markers. Opening reads
 * only registration/health; target actions additionally require loaded/VERIFIED sites and live NPCs.
 * Production uses separate config keys and explicitly confirmed coordinates, never QA fallback values.
 * No survey/candidate file causes world writes or guessed coordinates/identities.
 */
final class LaterNativeSiteBinder {
    static final String CONFIG_SOURCE_DIR = "qa-later-canonical-source-dir";
    static final String CONFIG_FULL_SEASON_JSON = "qa-later-full-season-json";
    static final String CONFIG_SITE_BINDINGS = "qa-later-site-bindings";
    static final String CONFIG_NODE_MARKERS = "qa-later-node-markers";
    static final String CONFIG_TEAM_FACILITIES = "qa-later-team-facilities";
    static final String CONFIG_WASHER_RECIPES = "qa-later-washer-recipes";
    static final String CONFIG_INGOT_FACTORY_RECIPES = "qa-later-ingot-factory-recipes";
    static final String CONFIG_ROUTE_GEOMETRY = "qa-later-route-geometry";
    static final String CONFIG_C10_WINDOW = "qa-later-c10-network-window";
    static final String CONFIG_C13_WINDOW = "qa-later-c13-energy-window";

    private final JavaPlugin plugin;
    private final SeasonC8SharedRuntime shared;
    private final String world = LaterChapterModels.REQUIRED_WORLD;
    private final Path sourceDir;
    private final Path fullSeasonJson;
    private final Map<String, SiteSpec> sites;
    private final Map<String, NodeMarkerSpec> nodeMarkers;
    private final Map<String, TeamSpec> teamByGoal;
    private final Map<String, LaterRouteGeometry> routesByGoal;
    private final Era3C9RecipePolicy recipePolicy;
    private final NativeRegistration c10Registration;
    private final NativeRegistration c13Registration;

    private final boolean production;

    private String key(String qaKey) { return LaterSeasonPolicy.configKey(qaKey, production); }

    LaterNativeSiteBinder(JavaPlugin plugin, SeasonC8SharedRuntime shared) {
        this(plugin, shared, false);
    }

    LaterNativeSiteBinder(JavaPlugin plugin, SeasonC8SharedRuntime shared, boolean production) {
        this.production = production;
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.plugin = java.util.Objects.requireNonNull(plugin, "plugin");
        this.shared = java.util.Objects.requireNonNull(shared, "shared");
        String sourceRaw = plugin.getConfig().getString(key(CONFIG_SOURCE_DIR), "");
        String fullRaw = plugin.getConfig().getString(key(CONFIG_FULL_SEASON_JSON), "");
        if (sourceRaw == null || sourceRaw.isBlank() || fullRaw == null || fullRaw.isBlank()) {
            throw new IllegalStateException("missing " + CONFIG_SOURCE_DIR + " or " + CONFIG_FULL_SEASON_JSON);
        }
        this.sourceDir = Path.of(sourceRaw.trim()).toAbsolutePath().normalize();
        this.fullSeasonJson = Path.of(fullRaw.trim()).toAbsolutePath().normalize();
        if (!Files.isDirectory(sourceDir) || !Files.isRegularFile(fullSeasonJson)) {
            throw new IllegalStateException("canonical later source dir / full-season JSON not found");
        }

        TreeMap<String, SiteSpec> siteMap = new TreeMap<>();
        for (String line : plugin.getConfig().getStringList(key(CONFIG_SITE_BINDINGS))) {
            SiteSpec spec = LaterSeasonPolicy.parseSiteSpec(line);
            if (spec == null) throw new IllegalStateException("invalid " + CONFIG_SITE_BINDINGS + " line");
            if (production && (!spec.explicitCoords() || !LaterSeasonPolicy.productionSiteIdentity(
                    spec.refId(), spec.npcId(), LaterSeasonPolicy.parseUuid(spec.npcUuid()))
                    || !LaterSeasonPolicy.productionSiteIdentity(spec.regionId(), null, null))) {
                throw new IllegalStateException("production requires confirmed coordinates/non-QA site identities");
            }
            if (siteMap.put(spec.refId(), spec) != null) {
                throw new IllegalStateException("duplicate site binding: " + spec.refId());
            }
        }
        if (siteMap.isEmpty()) throw new IllegalStateException("no explicit " + CONFIG_SITE_BINDINGS + " configured");
        this.sites = java.util.Collections.unmodifiableMap(siteMap);

        LinkedHashMap<String, NodeMarkerSpec> markers = new LinkedHashMap<>();
        for (String line : plugin.getConfig().getStringList(key(CONFIG_NODE_MARKERS))) {
            NodeMarkerSpec marker = LaterSeasonPolicy.parseNodeMarkerSpec(line);
            if (marker == null) throw new IllegalStateException("invalid " + CONFIG_NODE_MARKERS + " line");
            if (production && (!LaterSeasonPolicy.productionSiteIdentity(marker.siteRef(), marker.nodeId(),
                    LaterSeasonPolicy.parseUuid(marker.entityUuid()))))
                throw new IllegalStateException("production marker cannot use QA/synthetic identity");
            if (markers.put(marker.key(), marker) != null) {
                throw new IllegalStateException("duplicate node marker: " + marker.key());
            }
        }
        this.nodeMarkers = java.util.Collections.unmodifiableMap(markers);

        LinkedHashMap<String, TeamSpec> teams = new LinkedHashMap<>();
        for (String line : plugin.getConfig().getStringList(key(CONFIG_TEAM_FACILITIES))) {
            TeamSpec team = LaterSeasonPolicy.parseTeamSpec(line);
            if (team == null || (production && team.representative() != null))
                throw new IllegalStateException("invalid team facility; production requires SELF|-");
            if (teams.put(team.goalId(), team) != null) {
                throw new IllegalStateException("duplicate team facility goal: " + team.goalId());
            }
        }
        this.teamByGoal = java.util.Collections.unmodifiableMap(teams);

        LinkedHashMap<String, LaterRouteGeometry> routes = new LinkedHashMap<>();
        for (String line : plugin.getConfig().getStringList(key(CONFIG_ROUTE_GEOMETRY))) {
            LaterRouteGeometry geometry = LaterSeasonPolicy.parseRouteSpec(line);
            if (geometry == null) throw new IllegalStateException("invalid " + CONFIG_ROUTE_GEOMETRY + " line");
            String[] p = line.trim().split("\\|", -1);
            if (routes.put(p[0].trim(), geometry) != null) {
                throw new IllegalStateException("duplicate route geometry goal: " + p[0].trim());
            }
        }
        this.routesByGoal = java.util.Collections.unmodifiableMap(routes);

        this.recipePolicy = Era3C9RecipePolicy.parseConfig(
                plugin.getConfig().getString(key(CONFIG_WASHER_RECIPES), ""),
                plugin.getConfig().getString(key(CONFIG_INGOT_FACTORY_RECIPES), ""));
        String c10Raw = plugin.getConfig().getString(key(CONFIG_C10_WINDOW), "");
        String c13Raw = plugin.getConfig().getString(key(CONFIG_C13_WINDOW), "");
        NativeRegistration c10 = null, c13 = null;
        if (c10Raw != null && !c10Raw.isBlank()) {
            c10 = LaterSeasonPolicy.parseWindowRegistration(NativeKind.NETWORK_IO_BATCH, c10Raw);
            if (c10 == null) throw new IllegalStateException("invalid " + CONFIG_C10_WINDOW);
        }
        if (c13Raw != null && !c13Raw.isBlank()) {
            c13 = LaterSeasonPolicy.parseWindowRegistration(NativeKind.ENERGY_GRID_LOAD, c13Raw);
            if (c13 == null) throw new IllegalStateException("invalid " + CONFIG_C13_WINDOW);
        }
        if (production && ((c10 != null && c10.ownerRep() != null) || (c13 != null && c13.ownerRep() != null)))
            throw new IllegalStateException("production windows require SELF owner template");
        this.c10Registration = c10;
        this.c13Registration = c13;
    }

    // ------------------------------------------------------------------ config accessors

    Path sourceJsonFor(int chapterId) {
        return sourceDir.resolve("C" + chapterId + "-CANONICAL-SOURCE.json");
    }

    Path fullSeasonJson() { return fullSeasonJson; }
    Era3C9RecipePolicy recipePolicy() { return recipePolicy; }
    NativeRegistration c10Registration() { return c10Registration; }
    NativeRegistration c13Registration() { return c13Registration; }
    SiteSpec siteSpec(String refId) { return sites.get(refId); }
    TeamSpec teamSpec(String goalId) { return teamByGoal.get(goalId); }
    Map<String, NodeMarkerSpec> nodeMarkers() { return nodeMarkers; }
    Map<String, SiteSpec> sites() { return sites; }
    String world() { return world; }

    // ------------------------------------------------------------------ fixture construction from real config

    /** Builds the per-chapter fixture for pending compile; requires bindings exactly for referenced sites. */
    LaterSiteFixture fixtureForSource(int chapterId, Path sourceJson) {
        Map<String, Object> sourceRaw = FullSeasonJson.readObjectFile(sourceJson);
        Map<String, Object> chapterRaw = FullSeasonJson.reqObject(sourceRaw, "chapter", "$.chapter");
        String chapterCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(chapterRaw));
        List<LaterGoal> goals = LaterChapterModels.parseGoals(chapterCanonical, chapterId);
        Set<String> referenced = new TreeSet<>();
        Set<String> npcSites = new TreeSet<>();
        Map<String, LaterRouteGeometry> routeNeeded = new TreeMap<>();
        for (LaterGoal g : goals) {
            referenced.addAll(g.siteRefs());
            if (g.operationKind() == OperationKind.NPC_INTERACT) npcSites.addAll(g.siteRefs());
            if (g.operationKind() == OperationKind.BOAT_ROUTE_RUN
                    || g.operationKind() == OperationKind.VOYAGE_WATER_CHUNKS) {
                LaterRouteGeometry geom = routesByGoal.get(g.goalId());
                if (geom == null) {
                    throw new IllegalStateException("missing " + CONFIG_ROUTE_GEOMETRY + " for " + g.goalId());
                }
                routeNeeded.put(g.goalId(), geom);
            }
        }
        Map<String, Object> sourceSites = FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.relevantSites");
        Map<String, Binding> bindings = new TreeMap<>();
        for (String refId : referenced) {
            SiteSpec spec = sites.get(refId);
            if (spec == null) throw new IllegalStateException("missing " + CONFIG_SITE_BINDINGS + " for " + refId);
            Map<String, Object> srcSite = FullSeasonJson.asObject(sourceSites.get(refId), "$.relevantSites." + refId);
            String status = FullSeasonJson.reqString(srcSite, "status", "$.relevantSites." + refId);
            if (!LaterSeasonPolicy.siteConfigAcceptable(status, spec.explicitCoords())) {
                throw new IllegalStateException("TBD/candidate site requires explicit Root coordinates: " + refId);
            }
            boolean npc = npcSites.contains(refId);
            if (npc && !spec.hasNpc()) throw new IllegalStateException("NPC site needs npcId+npcUuid: " + refId);
            if (!npc && spec.hasNpc()) throw new IllegalStateException("non-NPC site must not carry NPC identity: " + refId);
            bindings.put(refId, new Binding(refId,
                    spec.explicitCoords() ? spec.x() : null,
                    spec.explicitCoords() ? spec.y() : null,
                    spec.explicitCoords() ? spec.z() : null,
                    npc ? spec.npcId() : null,
                    npc ? LaterSeasonPolicy.parseUuid(spec.npcUuid()) : null));
        }
        return LaterSiteFixture.of(world, bindings, routeNeeded);
    }

    /** Verifies configured bindings still exactly describe the frozen chapter content (never rewrites it). */
    void verifyFrozenContent(LaterContent content) {
        if (production != LaterChapterModels.MODE_PRODUCTION_CANONICAL.equals(content.mode()))
            throw new IllegalStateException("configured activation/content mode mismatch");
        for (LaterSite site : content.sites().values()) {
            SiteSpec spec = sites.get(site.refId());
            if (spec == null) throw new IllegalStateException("missing site binding for frozen site " + site.refId());
            if (spec.explicitCoords() && (Double.compare(spec.x(), site.x()) != 0
                    || Double.compare(spec.y(), site.y()) != 0 || Double.compare(spec.z(), site.z()) != 0)) {
                throw new IllegalStateException("configured coordinates differ from frozen site " + site.refId());
            }
            if (spec.hasNpc() != site.hasNpcBinding()) {
                throw new IllegalStateException("configured NPC binding differs from frozen site " + site.refId());
            }
            if (site.hasNpcBinding()) {
                UUID configured = LaterSeasonPolicy.parseUuid(spec.npcUuid());
                if (configured == null || !site.npcId().equals(spec.npcId())
                        || !site.npcUuid().equals(configured)) {
                    throw new IllegalStateException("configured NPC identity differs from frozen site " + site.refId());
                }
            }
        }
    }

    // ------------------------------------------------------------------ live main-thread verification

    /** Opening only: actual registered/public/protected and fault-free, including WAITING_UNLOADED. */
    void verifyContentRegistered(LaterContent content) {
        verifyFrozenContent(content);
        for (LaterSite s : content.sites().values()) {
            if(readOnlyLiaison(s)&&content.goals().stream().anyMatch(g->g.siteRefs().contains(s.refId())&&g.operationKind()!=OperationKind.NPC_INTERACT))throw new IllegalStateException("read-only liaison only supports NPC interaction");
            if (!verifySiteRegistered(s)) throw new IllegalStateException("site registration blocked: " + s.refId());
        }
    }

    /** Existing liaison is read-only and sits on a claimed spawn chunk. Never claim/protect/modify it. */
    private boolean readOnlyLiaison(LaterSite s) {
        if(!production||s==null||!"npc_survivor_liaison".equals(s.refId())||!s.hasNpcBinding())return false;
        SiteSpec spec=sites.get(s.refId());
        return spec!=null&&"read_only_liaison".equals(spec.regionId())&&world.equals(s.worldName())
                &&Double.compare(s.x(),11.5)==0&&Double.compare(s.y(),72.0)==0&&Double.compare(s.z(),13.5)==0
                &&"00000000-0000-4000-8000-000000000001".equals(s.npcId())
                &&s.npcUuid().toString().equals(s.npcId());
    }
    private boolean readOnlyNpcRegistered(LaterSite s,boolean mustBeLoaded) {
        if(!readOnlyLiaison(s)||!s.npcUuid().equals(liveRegisteredNpcUuid(s.npcId())))return false;
        try {
            var live=FancyNpcsPlugin.get().getNpcManager().getNpcById(s.npcId());
            Location l=live.getData().getLocation();
            return l!=null&&l.getWorld()!=null&&world.equals(l.getWorld().getName())
                    &&(!mustBeLoaded||l.getWorld().isChunkLoaded(l.getBlockX()>>4,l.getBlockZ()>>4))
                    &&Math.abs(l.getX()-s.x())<=0.5&&Math.abs(l.getY()-s.y())<=0.5&&Math.abs(l.getZ()-s.z())<=0.5;
        }catch(RuntimeException|LinkageError ex){return false;}
    }
    private boolean verifySiteRegistered(LaterSite s) {
        if(readOnlyLiaison(s))return readOnlyNpcRegistered(s,false);
        if (!Bukkit.isPrimaryThread()) return false;
        SiteSpec spec = sites.get(s.refId());
        RegionQueryService regions = shared.regionQuery();
        if (spec == null || regions == null || !regions.isBusinessAvailable()) return false;
        RegionSnapshot r = regions.getRegion(spec.regionId()).orElse(null);
        return r != null && LaterSeasonPolicy.registeredSiteReady(r, spec.regionId(), world,
                regions.isProtectedCoreChunk(world, r.centerX() >> 4, r.centerZ() >> 4))
                && Math.abs(r.centerX() - Math.floor(s.x())) <= 1.0
                && Math.abs(r.centerY() - s.y()) <= 2.0
                && Math.abs(r.centerZ() - Math.floor(s.z())) <= 1.0;
    }

    boolean targetLive(LaterSite s) {
        if(readOnlyLiaison(s))return readOnlyNpcRegistered(s,true);
        return s != null && verifySiteLive(s.refId(), s.x(), s.y(), s.z())
                && (!s.hasNpcBinding() || (s.npcUuid().equals(liveRegisteredNpcUuid(s.npcId()))
                && liveNpcNearSite(s.npcId(), s.x(), s.y(), s.z())));
    }

    /** Real public protected-core region + loaded chunk + coordinate binding for one frozen site. */
    boolean verifySiteLive(String refId, double x, double y, double z) {
        try {
            if (!Bukkit.isPrimaryThread()) return false;
            SiteSpec spec = sites.get(refId);
            if (spec == null) return false;
            World w = Bukkit.getWorld(world);
            if (w == null) return false;
            int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
            if (!w.isChunkLoaded(bx >> 4, bz >> 4)) return false;
            RegionQueryService regions = shared.regionQuery();
            if (regions == null || !regions.isBusinessAvailable()) return false;
            RegionSnapshot region = regions.getRegion(spec.regionId()).orElse(null);
            if (region == null || !region.id().equals(spec.regionId()) || !world.equals(region.world())) return false;
            if (region.state() == RegionState.UNDISCOVERED
                    || region.operationalState() != RegionOperationalState.ACTIVE) return false;
            int ccx = region.centerX() >> 4, ccz = region.centerZ() >> 4;
            boolean protectedCore = regions.isProtectedCoreChunk(world, ccx, ccz);
            if (!"VERIFIED".equals(region.verificationState())
                    || !SeasonDefensePolicy.isAuthorizedSite(region, spec.regionId(), world, protectedCore)) return false;
            if (!w.isChunkLoaded(ccx, ccz)) return false;
            return Math.abs(region.centerX() - Math.floor(x)) <= 1.0
                    && Math.abs(region.centerY() - y) <= 2.0
                    && Math.abs(region.centerZ() - Math.floor(z)) <= 1.0;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Real FancyNpcs manager object + canonical persistent NpcData UUID verification (same rule as C8). */
    UUID liveRegisteredNpcUuid(String npcId) {
        if (npcId == null || npcId.isBlank() || !Bukkit.isPrimaryThread()) return null;
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("FancyNpcs")) return null;
            FancyNpcsPlugin api = FancyNpcsPlugin.get();
            if (api == null || api.getNpcManager() == null) return null;
            Npc live = api.getNpcManager().getNpcById(npcId);
            if (live == null || live.getData() == null) return null;
            String liveDataId = live.getData().getId();
            Npc managerAgain = api.getNpcManager().getNpcById(npcId);
            boolean sameLiveObject = managerAgain == live;
            if (!npcId.equals(liveDataId) || !sameLiveObject) return null;
            return Era1FancyNpcsBridgeListener.persistentUuid(liveDataId, true);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /** Live NPC location must be in the frozen world and within the frozen NPC site proximity. */
    boolean liveNpcNearSite(String npcId, double siteX, double siteY, double siteZ) {
        if (npcId == null) return false;
        try {
            FancyNpcsPlugin api = FancyNpcsPlugin.get();
            if (api == null || api.getNpcManager() == null) return false;
            Npc live = api.getNpcManager().getNpcById(npcId);
            if (live == null || live.getData() == null) return false;
            Location l = live.getData().getLocation();
            if (l == null || l.getWorld() == null || !world.equals(l.getWorld().getName())) return false;
            if (!l.getWorld().isChunkLoaded(l.getBlockX() >> 4, l.getBlockZ() >> 4)) return false;
            double r = LaterChapterEngine.NPC_PROXIMITY_RADIUS;
            double dx = l.getX() - siteX, dy = l.getY() - siteY, dz = l.getZ() - siteZ;
            return dx * dx + dy * dy + dz * dz <= r * r;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Full live verification of every site (region/loaded/protection) + NPC persistent UUID for one chapter. */
    void verifyContentLive(LaterContent content) {
        verifyFrozenContent(content);
        for (LaterSite site : content.sites().values()) {
            if (!verifySiteLive(site.refId(), site.x(), site.y(), site.z())) {
                throw new IllegalStateException("live public protected-core region/loaded chunk check failed for " + site.refId());
            }
            if (site.hasNpcBinding()) {
                UUID live = liveRegisteredNpcUuid(site.npcId());
                if (live == null || !live.equals(site.npcUuid()) || !liveNpcNearSite(site.npcId(), site.x(), site.y(), site.z())) {
                    throw new IllegalStateException("live FancyNpcs persistent UUID/location check failed for " + site.refId());
                }
            }
        }
    }

    // ------------------------------------------------------------------ node markers

    NodeMarkerSpec findBlockMarker(String worldName, int x, int y, int z, Block block) {
        if (!world.equals(worldName) || block == null) return null;
        String material = block.getType() == null ? "" : block.getType().name().toUpperCase(java.util.Locale.ROOT);
        for (NodeMarkerSpec m : nodeMarkers.values()) {
            if (m.entity() || !world.equals(m.world())) continue;
            if (Math.floor(m.x()) != x || Math.floor(m.y()) != y || Math.floor(m.z()) != z) continue;
            if (!m.markerType().equals(material)) continue;
            return m;
        }
        return null;
    }

    NodeMarkerSpec findEntityMarker(String worldName, String entityType, UUID entityUuid, Location entityLoc) {
        if (!world.equals(worldName) || entityType == null || entityUuid == null || entityLoc == null
                || entityLoc.getWorld() == null) return null;
        for (NodeMarkerSpec m : nodeMarkers.values()) {
            if (!m.entity() || !world.equals(m.world())) continue;
            if (!m.markerType().equals(entityType.toUpperCase(java.util.Locale.ROOT))) continue;
            if (!entityUuid.toString().equals(m.entityUuid())) continue;
            if (Math.floor(m.x()) != entityLoc.getBlockX() || Math.floor(m.y()) != entityLoc.getBlockY()
                    || Math.floor(m.z()) != entityLoc.getBlockZ()) continue;
            return m;
        }
        return null;
    }

    // ------------------------------------------------------------------ generic small helpers

    static List<String> configList(JavaPlugin plugin, String key) {
        List<String> raw = plugin.getConfig().getStringList(key);
        return raw == null ? List.of() : new ArrayList<>(raw);
    }
}
