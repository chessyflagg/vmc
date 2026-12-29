package io.wasteland.progression.season;

/**
 * Runtime activation mode of the season facade.
 * LEGACY_DEFAULT is ALWAYS the default when no active-season.pointer exists.
 */
public enum SeasonMode {
    /** Default production-safe mode: uses legacy P2 CampaignLedger/P2A untouched, creates zero new files. */
    LEGACY_DEFAULT,
    /** New season active (only when active-season.pointer is RESUMED, verified, and explicitly authorized). */
    SEASON_ACTIVE,
    /** Fail-closed state: pointer exists but unauthorized, corrupt, incomplete, or hash-drifted. */
    FAIL_CLOSED
}
