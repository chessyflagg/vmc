package io.wasteland.progression.season;

import java.util.UUID;

/**
 * P3-103 pure player-eligibility policy separating isolated QA identities from ordinary real players.
 *
 * <p>QA policy keeps the exact historical synthetic whitelist (never widened). Production policy accepts
 * any non-null legitimate player UUID except the known QA/synthetic fixture identities, and enforces non-OP
 * only where an OP flag is actually available. Game-mode / world / online checks remain at the existing
 * Bukkit entry points (commands, menu, defense runtime, reward services) and are never assumed here.</p>
 */
public interface SeasonActorPolicy {

    /** UI / reward / defense action eligibility. {@code isOp} is only consulted by the production policy. */
    boolean allowsPlayerAction(UUID playerUuid, boolean isOp);

    /** Ledger-side shared-contribution identity check (cold-read restore and write). */
    boolean allowsSharedContributionIdentity(UUID playerUuid);

    /** Stable QA singleton: identity comparisons stay consistent across composition objects. */
    SeasonActorPolicy QA_ONLY = new SeasonActorPolicy() {
        @Override public boolean allowsPlayerAction(UUID playerUuid, boolean isOp) {
            return SeasonPluginGate.isQaMutationWhitelistedPlayer(playerUuid);
        }
        @Override public boolean allowsSharedContributionIdentity(UUID playerUuid) {
            return SeasonPluginGate.isQaMutationWhitelistedPlayer(playerUuid);
        }
    };

    /** Stable production singleton (same pure semantics as {@link #productionRealPlayers()}). */
    SeasonActorPolicy PRODUCTION_REAL_PLAYERS = new SeasonActorPolicy() {
        @Override public boolean allowsPlayerAction(UUID playerUuid, boolean isOp) {
            return !isOp && SeasonPluginGate.isProductionPlayerIdentity(playerUuid);
        }
        @Override public boolean allowsSharedContributionIdentity(UUID playerUuid) {
            return SeasonPluginGate.isProductionPlayerIdentity(playerUuid);
        }
    };

    /** Exact legacy QA behavior: synthetic whitelist only, nothing added. */
    static SeasonActorPolicy qaOnly() {
        return QA_ONLY;
    }

    /**
     * Production new-season policy: ordinary real player UUIDs (non-QA/synthetic fixture identities).
     * OP accounts are refused for player actions; shared-contribution ledger identities never carry an OP flag.
     */
    static SeasonActorPolicy productionRealPlayers() {
        return PRODUCTION_REAL_PLAYERS;
    }
}
