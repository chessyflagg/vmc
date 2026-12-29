package io.wasteland.progression.later;

import io.wasteland.progression.later.LaterChapterModels.LaterRouteGeometry;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Explicit Root-confirmed QA fixture for the physical sites, NPC identities and optional route geometry
 * of one later chapter (C9-C16). It is a synthetic declaration, never proof of a live server placement.
 * Canonical sites that already carry coordinates are pinned; TBD sites require explicit coordinates here.
 */
public record LaterSiteFixture(
        String worldName,
        boolean rootConfirmed,
        Map<String, Binding> bindings,
        Map<String, LaterRouteGeometry> routeGeometry) {

    private static final Pattern WORLD_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern REF_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern NPC_ID_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final double MAX_COORD = 30_000_000.0;

    /** One site binding: coordinates may be null only when canonical source already pins them. */
    public record Binding(String refId, Double x, Double y, Double z, String npcId, UUID npcUuid) {
        public Binding {
            refId = LaterChapterModels.trim(refId);
            npcId = npcId == null ? null : npcId.trim();
            if (!REF_RE.matcher(refId).matches()) {
                throw new IllegalArgumentException("invalid site ref in fixture: " + refId);
            }
            boolean anyCoord = x != null || y != null || z != null;
            boolean allCoord = x != null && y != null && z != null;
            if (anyCoord && !allCoord) {
                throw new IllegalArgumentException("fixture coordinates must be all present or all null: " + refId);
            }
            if (allCoord) {
                requireFinite(x);
                requireFinite(y);
                requireFinite(z);
            }
            if ((npcId == null) != (npcUuid == null)) {
                throw new IllegalArgumentException("fixture must provide both npcId and npcUuid or neither: " + refId);
            }
            if (npcId != null && !NPC_ID_RE.matcher(npcId).matches()) {
                throw new IllegalArgumentException("invalid fixture npcId: " + refId);
            }
        }

        public boolean hasCoords() {
            return x != null && y != null && z != null;
        }

        public boolean hasNpc() {
            return npcId != null && npcUuid != null;
        }
    }

    public LaterSiteFixture {
        worldName = LaterChapterModels.trim(worldName);
        if (!LaterChapterModels.REQUIRED_WORLD.equals(worldName) || !WORLD_RE.matcher(worldName).matches()) {
            throw new IllegalArgumentException("later fixture world must be " + LaterChapterModels.REQUIRED_WORLD);
        }
        if (!rootConfirmed) {
            throw new IllegalArgumentException("later fixture requires explicit Root confirmation (rootConfirmed=true)");
        }
        TreeMap<String, Binding> bs = new TreeMap<>();
        if (bindings == null) throw new IllegalArgumentException("later fixture bindings are required");
        for (var e : bindings.entrySet()) {
            Binding b = e.getValue();
            if (b == null || e.getKey() == null || !e.getKey().equals(b.refId())) {
                throw new IllegalArgumentException("fixture binding key/ref mismatch: " + e.getKey());
            }
            bs.put(e.getKey(), b);
        }
        bindings = Collections.unmodifiableMap(bs);
        TreeMap<String, LaterRouteGeometry> routes = new TreeMap<>();
        if (routeGeometry != null) {
            for (var e : routeGeometry.entrySet()) {
                if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null) {
                    throw new IllegalArgumentException("invalid route geometry entry");
                }
                routes.put(e.getKey(), e.getValue());
            }
        }
        routeGeometry = Collections.unmodifiableMap(routes);
    }

    public static LaterSiteFixture of(String worldName, Map<String, Binding> bindings) {
        return new LaterSiteFixture(worldName, true, bindings, Map.of());
    }

    public static LaterSiteFixture of(String worldName, Map<String, Binding> bindings,
                                      Map<String, LaterRouteGeometry> routeGeometry) {
        return new LaterSiteFixture(worldName, true, bindings, routeGeometry);
    }

    public Binding binding(String refId) {
        return bindings.get(refId);
    }

    private static void requireFinite(Double boxed) {
        double value = boxed;
        if (!Double.isFinite(value) || Math.abs(value) > MAX_COORD) {
            throw new IllegalArgumentException("fixture coordinate invalid: " + value);
        }
    }
}
