package io.wasteland.progression.travel;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Authoritative read-only boundary for public route coupon destinations (P3-120 / rev4).
 *
 * A route stop may only be returned when:
 * - the site is a real, opened public NPC station in the authoritative route catalog;
 * - the requesting player has personally first-visited that exact public site;
 * - coordinates/world come from the authoritative catalog, NEVER from player-entered text.
 *
 * Default implementation remains fail-closed ({@link #NONE}). The rev4 additions are default
 * methods so existing provider implementations stay source-compatible:
 * - {@link #inspect} / {@link #inspectVisible} provide native Chinese status/reason text for
 *   known visited sites without revealing hidden or unvisited site names/locations;
 * - {@link #resolveForTravelAsync} allows bounded non-generating loading of already generated
 *   destination/verification chunks through {@link ChunkLoadCoordinator}.
 */
@FunctionalInterface
public interface PublicRouteDirectory {
    PublicRouteDirectory NONE = (player, routeId) -> Optional.empty();

    record RouteStop(
            String id,
            String displayNameZh,
            String worldName,
            int x,
            int y,
            int z,
            boolean siteOpened,
            boolean playerVisited) {
        public RouteStop {
            Objects.requireNonNull(id, "id");
            displayNameZh = displayNameZh == null ? "" : displayNameZh.trim();
            Objects.requireNonNull(worldName, "worldName");
        }
    }

    enum Availability {
        READY,
        NEEDS_CHUNK_LOAD,
        REGION_WAITING,
        LOCKED,
        FIRST_VISIT_REQUIRED,
        HIDDEN,
        UNAVAILABLE
    }

    /**
     * Read-only player-facing route status. For unvisited/hidden/unavailable sites implementations
     * MUST leave {@code labelZh} empty and MUST NOT include coordinates or hidden names in
     * {@code detailZh}. {@link #visible()} is therefore also a disclosure guard.
     */
    record RouteStatus(String routeId, String labelZh, Availability availability, String detailZh) {
        public RouteStatus {
            Objects.requireNonNull(routeId, "routeId");
            labelZh = labelZh == null ? "" : labelZh.trim();
            availability = availability == null ? Availability.UNAVAILABLE : availability;
            detailZh = detailZh == null ? "" : detailZh.trim();
        }

        /** True only for a known, visited, publicly disclosed site. */
        public boolean visible() {
            if (labelZh.isBlank()) return false;
            return availability == Availability.READY
                    || availability == Availability.NEEDS_CHUNK_LOAD
                    || availability == Availability.REGION_WAITING
                    || availability == Availability.LOCKED;
        }

        public boolean ready() {
            return availability == Availability.READY;
        }
    }

    record AsyncResult(boolean ok, RouteStop stop, String reasonCode, String detailZh) {
        public AsyncResult {
            reasonCode = reasonCode == null ? "" : reasonCode;
            detailZh = detailZh == null ? "" : detailZh.trim();
            if (ok) Objects.requireNonNull(stop, "stop");
        }

        public static AsyncResult success(RouteStop stop) {
            return new AsyncResult(true, Objects.requireNonNull(stop, "stop"), "OK", "安全校验通过。");
        }

        public static AsyncResult failure(String reasonCode, String detailZh) {
            return new AsyncResult(false, null, reasonCode, detailZh);
        }
    }

    @FunctionalInterface
    interface Cancel {
        Cancel NONE = () -> {
        };

        void cancel();
    }

    /** Must be side-effect free; returns empty when unknown, unopened, unvisited, or unavailable. */
    Optional<RouteStop> resolveForTravel(UUID player, String routeId);

    default java.util.Set<String> visibleRoutes(UUID player) {
        return java.util.Set.of();
    }

    /**
     * Default fail-closed status for legacy providers: no hidden/unvisited details are ever
     * disclosed. A provider that can resolve the stop synchronously is reported ready.
     */
    default RouteStatus inspect(UUID player, String routeId) {
        if (player == null || routeId == null) {
            return new RouteStatus(String.valueOf(routeId), "", Availability.FIRST_VISIT_REQUIRED,
                    "站点不存在、未开放或你尚未亲自到访；未亲访站点不显示名称与位置。");
        }
        Optional<RouteStop> stop = resolveForTravel(player, routeId);
        if (stop.isPresent() && stop.get().siteOpened() && stop.get().playerVisited()
                && routeId.equals(stop.get().id())) {
            String label = stop.get().displayNameZh().isBlank() ? stop.get().id() : stop.get().displayNameZh();
            return new RouteStatus(routeId, label, Availability.READY, "可传送（点击预览确认）。");
        }
        return new RouteStatus(routeId, "", Availability.FIRST_VISIT_REQUIRED,
                "站点不存在、未开放或你尚未亲自到访；未亲访站点不显示名称与位置。");
    }

    /**
     * Returns only known, visited, publicly disclosed statuses. Default legacy providers fall back
     * to {@link #visibleRoutes} and never expose more than that provider already disclosed.
     */
    default List<RouteStatus> inspectVisible(UUID player) {
        java.util.ArrayList<RouteStatus> out = new java.util.ArrayList<>();
        for (String id : visibleRoutes(player)) {
            RouteStatus status = inspect(player, id);
            if (status.visible()) out.add(status);
        }
        return List.copyOf(out);
    }

    /**
     * Async resolution with bounded, non-generating chunk loading. Default implementation keeps
     * the contract for legacy providers by calling {@link #resolveForTravel} synchronously.
     */
    default Cancel resolveForTravelAsync(UUID player, String routeId, ChunkLoadCoordinator loader,
                                         Consumer<AsyncResult> callback) {
        Objects.requireNonNull(callback, "callback");
        Optional<RouteStop> stop = resolveForTravel(player, routeId);
        if (stop.isPresent() && routeId != null && routeId.equals(stop.get().id())) {
            callback.accept(AsyncResult.success(stop.get()));
        } else {
            callback.accept(AsyncResult.failure("ROUTE_UNKNOWN",
                    "站点不存在、未开放或你尚未亲自到访；未亲访站点不显示名称与位置。"));
        }
        return Cancel.NONE;
    }
}
