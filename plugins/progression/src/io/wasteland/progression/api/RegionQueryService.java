package io.wasteland.progression.api;

import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Location;

/**
 * Read-only query service registered on Bukkit ServicesManager for cross-module
 * consumers (Handbook, SpawnBalance, NPC/BlueMap, future P1-B/P2 extensions).
 */
public interface RegionQueryService {
    boolean isEnabled();

    /**
     * Facility anchor & core-chunk protection domain.
     * Remains active whenever regions.yml is valid and enabled=true, even if the region ledger faults.
     */
    default boolean isProtectionActive() {
        return isEnabled();
    }

    /**
     * Region gameplay business domain (discovery, contributions, rewards, transitions).
     * Degrades independently when the region ledger is unavailable or faulted, without affecting
     * facility protection or main campaign progression.
     */
    default boolean isBusinessAvailable() {
        return isEnabled();
    }

    Optional<RegionSnapshot> getRegion(String regionId);

    Collection<RegionSnapshot> getAllRegions();

    Optional<RegionSnapshot> getRegionAt(Location loc);

    boolean isInRestoredSafeZone(Location loc);

    boolean isProtectedCoreChunk(String world, int chunkX, int chunkZ);

    boolean isProtectedAnchor(Location blockLoc);

    int getWorldEra();

    boolean isChapterDone(int chapterId);

    record ChunkCoord(int x, int z) {
    }

    /**
     * Read-only list of currently required chunk positions (critical anchor chunks and tracked
     * restored machine chunks) for a publicly visible region's live consistency verification.
     * Exposed only so consumers such as travel can asynchronously load EXISTING GENERATED chunks
     * and then re-run the normal verification flow. Empty for hidden, undiscovered, unavailable or
     * unknown regions, and never forces loading or generation. Default is empty (fail-closed).
     */
    default Set<ChunkCoord> requiredVerificationChunks(String regionId) {
        return Set.of();
    }

    /**
     * Requests a normal consistency recheck after required chunks have been loaded by the caller.
     * Implementations must run only the existing read-only reconcile logic, if still pending; this
     * method cannot force verification, clear faults, or bypass paused/transition/undiscovered
     * guards. Default is a no-op.
     */
    default void recheckVerification(String regionId) {
    }
}
