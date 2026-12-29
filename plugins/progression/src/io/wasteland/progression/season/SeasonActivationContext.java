package io.wasteland.progression.season;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * P3-103 single, minimal active-season context with an explicit lifecycle.
 *
 * <p>There is intentionally NO static mutable instance: one context object is owned by the plugin
 * composition root, passed down to the components that need identity eligibility, closed on disable or
 * boot failure, and then dropped (failure reset). QA and PRODUCTION origins are exclusive; the factory
 * methods select the matching actor policy, so QA whitelist rules can never leak into production and
 * production eligibility can never be used to widen a QA gate.</p>
 */
public final class SeasonActivationContext implements AutoCloseable {
    private final SeasonActivationOrigin origin;
    private final SeasonRuntimeFacade facade;
    private final SeasonActorPolicy actorPolicy;
    private boolean open;

    private SeasonActivationContext(SeasonActivationOrigin origin, SeasonRuntimeFacade facade, SeasonActorPolicy actorPolicy) {
        this.origin = Objects.requireNonNull(origin, "origin");
        if (origin != SeasonActivationOrigin.QA && origin != SeasonActivationOrigin.PRODUCTION) {
            throw new IllegalArgumentException("active context requires QA or PRODUCTION origin");
        }
        this.facade = Objects.requireNonNull(facade, "facade");
        this.actorPolicy = Objects.requireNonNull(actorPolicy, "actorPolicy");
        this.open = true;
    }

    /** QA context: only the existing isolated QA whitelist policy, no permission widening. */
    public static SeasonActivationContext qa(SeasonRuntimeFacade facade) {
        return new SeasonActivationContext(SeasonActivationOrigin.QA, facade, SeasonActorPolicy.qaOnly());
    }

    /** Production context: ordinary real-player identity policy (non-OP for actions). */
    public static SeasonActivationContext production(SeasonRuntimeFacade facade) {
        return new SeasonActivationContext(SeasonActivationOrigin.PRODUCTION, facade, SeasonActorPolicy.productionRealPlayers());
    }

    public SeasonActivationOrigin origin() { return origin; }
    public boolean isQa() { return origin == SeasonActivationOrigin.QA; }
    public boolean isProduction() { return origin == SeasonActivationOrigin.PRODUCTION; }
    public boolean isOpen() { return open; }
    public SeasonRuntimeFacade facade() { return facade; }
    public SeasonActorPolicy actorPolicy() { return actorPolicy; }
    public Optional<SeasonLedger> seasonLedger() { return facade.seasonLedger(); }
    public Optional<SeasonCompletionSource> completionSource() { return facade.completionSource(); }

    /** Context-scoped action eligibility; closed context refuses everything (fail-closed reset). */
    public boolean allowsPlayerAction(UUID playerUuid, boolean isOp) {
        return open && actorPolicy.allowsPlayerAction(playerUuid, isOp);
    }

    /** Context-scoped ledger shared-contribution identity eligibility. */
    public boolean allowsSharedContributionIdentity(UUID playerUuid) {
        return open && actorPolicy.allowsSharedContributionIdentity(playerUuid);
    }

    @Override
    public void close() {
        if (!open) return;
        open = false;
        try { facade.close(); } catch (Exception ignored) {}
    }
}
