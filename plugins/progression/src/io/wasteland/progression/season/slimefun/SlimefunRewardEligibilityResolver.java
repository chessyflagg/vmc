package io.wasteland.progression.season.slimefun;

import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.CatalogEntry;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.FrozenCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ApprovalEntry;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.FrozenApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ResearchClaim;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.DisplayState;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.ItemProbe;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.OptionPreview;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.PlayerProbe;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.PreviewResult;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.RewardLine;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.SettlementContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Pure eligibility resolver:
 * {@code frozen candidate whitelist ∩ frozen Root safety/research approval ∩ player's personal research}.
 *
 * <p>Every gate is fail-closed and short-circuits at the first failing stage. The resolver
 * never loads mutable configuration, never reads or writes a ledger/receipt/inventory,
 * never unlocks research, never infers research from items already owned and never creates
 * a reusable token. Its verdict is valid only for the immediate call; the existing atomic
 * reward transaction must call it again when freezing the final choice.</p>
 */
public final class SlimefunRewardEligibilityResolver {
    private final FrozenCatalog catalog; // nullable -> CATALOG_MISSING
    private final FrozenApproval approval; // nullable -> APPROVAL_MISSING
    private final SettlementContext settlement;

    public SlimefunRewardEligibilityResolver(FrozenCatalog catalog, FrozenApproval approval, SettlementContext settlement) {
        this.catalog = catalog;
        this.approval = approval;
        this.settlement = Objects.requireNonNull(settlement, "settlement");
    }

    public SettlementContext settlement() {
        return settlement;
    }

    public boolean hasFrozenCatalog() {
        return catalog != null;
    }

    public boolean hasFrozenApproval() {
        return approval != null;
    }

    public CandidateVerdict evaluate(CandidateRequest request, PlayerProbe player, ItemProbe item) {
        String id = request == null ? null : request.slimefunId();
        int qty = request == null ? 0 : request.quantity();
        List<SlimefunRewardFailure> failures = new ArrayList<>();

        // Stage 1: strict request shape.
        if (!SlimefunFrozenRewardCatalog.validId(id)) failures.add(SlimefunRewardFailure.INVALID_ID);
        if (qty < SlimefunRewardEligibility.MIN_QUANTITY || qty > SlimefunRewardEligibility.MAX_QUANTITY) {
            failures.add(SlimefunRewardFailure.INVALID_QUANTITY);
        }
        if (!failures.isEmpty()) return verdict(id, qty, -1, failures, null);

        // Stage 2: frozen candidate whitelist and frozen settlement era.
        if (catalog == null) {
            failures.add(SlimefunRewardFailure.CATALOG_MISSING);
            return verdict(id, qty, -1, failures, null);
        }
        Optional<CatalogEntry> entryOpt = catalog.lookup(id);
        if (entryOpt.isEmpty()) {
            failures.add(SlimefunRewardFailure.UNKNOWN_ID);
            return verdict(id, qty, -1, failures, null);
        }
        CatalogEntry entry = entryOpt.get();
        int minEra = entry.minEra();
        if (minEra > settlement.frozenEra()) {
            failures.add(SlimefunRewardFailure.ERA_TOO_LOW);
            return verdict(id, qty, minEra, failures, null);
        }

        // Stage 3: frozen Root evidence, version and catalog binding.
        if (approval == null) {
            failures.add(SlimefunRewardFailure.APPROVAL_MISSING);
            return verdict(id, qty, minEra, failures, null);
        }
        boolean versionMatches = SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(settlement.slimefunVersion())
                && approval.forVerifiedVersion()
                && approval.slimefunVersion().equals(settlement.slimefunVersion());
        if (!versionMatches) failures.add(SlimefunRewardFailure.VERSION_MISMATCH);
        if (!approval.catalogDigestSha256().equals(catalog.digestSha256())) {
            failures.add(SlimefunRewardFailure.APPROVAL_STALE);
        }
        ApprovalEntry approved = approval.entries().get(id);
        if (approved == null || !approved.safetyApproved()) {
            failures.add(SlimefunRewardFailure.SAFETY_NOT_APPROVED);
        }
        if (!failures.isEmpty()) return verdict(id, qty, minEra, failures, null);

        // Stage 4: runtime player/server environment.
        if (player == null) {
            failures.add(SlimefunRewardFailure.PLAYER_OFFLINE);
            return verdict(id, qty, minEra, failures, null);
        }
        if (!player.mainThread()) failures.add(SlimefunRewardFailure.NOT_MAIN_THREAD);
        if (!player.online()) failures.add(SlimefunRewardFailure.PLAYER_OFFLINE);
        if (failures.isEmpty()) {
            if (!player.slimefunAvailable()) failures.add(SlimefunRewardFailure.SLIMEFUN_UNAVAILABLE);
            if (!player.worldAvailable()) failures.add(SlimefunRewardFailure.WORLD_DISABLED);
        }
        if (!failures.isEmpty()) return verdict(id, qty, minEra, failures, null);

        // Stage 5: actual Slimefun registration, enablement and exact ItemStack identity.
        ItemProbe probe = item == null ? ItemProbe.notFound() : item;
        if (!probe.found()) {
            failures.add(SlimefunRewardFailure.ITEM_NOT_REGISTERED);
        } else {
            if (probe.disabled()) failures.add(SlimefunRewardFailure.ITEM_DISABLED);
            if (probe.disabledInWorld()) failures.add(SlimefunRewardFailure.WORLD_DISABLED);
            if (!probe.templateIdentityValid()) failures.add(SlimefunRewardFailure.ITEM_IDENTITY_MISMATCH);
            if (probe.templateIdentityValid() && probe.maxStackSize() > 0 && qty > probe.maxStackSize()) {
                failures.add(SlimefunRewardFailure.INVALID_QUANTITY);
            }
        }
        if (!failures.isEmpty()) return verdict(id, qty, minEra, failures, null);

        // Stage 6: verified research mapping and personal research.
        if (!approved.researchMappingVerified()) {
            failures.add(SlimefunRewardFailure.RESEARCH_MAPPING_NOT_VERIFIED);
            return verdict(id, qty, minEra, failures, null);
        }
        ResearchClaim claim = approved.researchClaim();
        if (probe.researchPresent() && !probe.researchReadable()
                && probe.researchKey() == null && probe.researchId() == null) {
            failures.add(SlimefunRewardFailure.RESEARCH_UNKNOWN);
            return verdict(id, qty, minEra, failures, null);
        }
        if (claim.kind() == SlimefunRewardApproval.ResearchKind.NO_RESEARCH) {
            if (probe.researchPresent()) {
                failures.add(SlimefunRewardFailure.RESEARCH_MAPPING_MISMATCH);
                return verdict(id, qty, minEra, failures, null);
            }
            if (!approved.noResearchApproved()) {
                failures.add(SlimefunRewardFailure.NO_RESEARCH_DEFAULT_DENY);
                return verdict(id, qty, minEra, failures, null);
            }
            if (!player.profileLoaded()) {
                failures.add(SlimefunRewardFailure.PROFILE_NOT_LOADED);
                return verdict(id, qty, minEra, failures, null);
            }
            // Research-free item explicitly reviewed and approved by Root, with loaded profile.
            return verdict(id, qty, minEra, failures, null);
        }

        boolean mappingMatches = probe.researchPresent()
                && claim.researchKey() != null
                && claim.researchKey().equals(probe.researchKey())
                && claim.researchId() != null
                && probe.researchId() != null
                && claim.researchId().equals(probe.researchId());
        if (!mappingMatches) {
            failures.add(SlimefunRewardFailure.RESEARCH_MAPPING_MISMATCH);
            return verdict(id, qty, minEra, failures, null);
        }
        String effectiveResearchKey = claim.researchKey();
        if (!player.profileLoaded()) {
            failures.add(SlimefunRewardFailure.PROFILE_NOT_LOADED);
            return verdict(id, qty, minEra, failures, effectiveResearchKey);
        }
        if (!probe.researchReadable()) {
            failures.add(SlimefunRewardFailure.RESEARCH_UNKNOWN);
            return verdict(id, qty, minEra, failures, effectiveResearchKey);
        }
        if (!probe.researchUnlocked()) {
            failures.add(SlimefunRewardFailure.NOT_RESEARCHED);
            return verdict(id, qty, minEra, failures, effectiveResearchKey);
        }
        return verdict(id, qty, minEra, failures, effectiveResearchKey);
    }

    /**
     * Atomic group eligibility. A group containing Slimefun lines is selectable only if every
     * Slimefun line passes; one failing line blocks the whole group and no partial package is
     * ever approved. Vanilla lines are shape-checked but delegated to the existing vanilla path.
     * A group without Slimefun lines is NOT_APPLICABLE. Mixed groups containing other typed
     * kinds (ENTITLEMENT/MEMENTO/TECH_BOX) next to Slimefun fail closed as UNSUPPORTED_TYPED_KIND.
     */
    public GroupVerdict evaluateGroup(GroupRequest request, PlayerProbe player, Function<String, ItemProbe> itemProbe) {
        if (request == null || request.lines() == null || request.lines().isEmpty()) {
            return blockedGroup(SlimefunRewardFailure.GROUP_EMPTY);
        }
        List<RewardLine> lines = request.lines();
        if (lines.size() > SlimefunRewardEligibility.MAX_GROUP_LINES) {
            return blockedGroup(SlimefunRewardFailure.GROUP_TOO_LARGE);
        }

        List<SlimefunRewardFailure> shapeFailures = new ArrayList<>();
        LinkedHashSet<String> seenSlimefunIds = new LinkedHashSet<>();
        List<RewardLine> slimefunLines = new ArrayList<>();
        boolean hasSlimefun = false;
        boolean hasOtherTyped = false;
        for (RewardLine line : lines) {
            if (line == null || line.kind() == null) {
                shapeFailures.add(SlimefunRewardFailure.INVALID_REWARD_LINE);
                continue;
            }
            if (line.kind() == LineKind.SLIMEFUN_ITEM) {
                hasSlimefun = true;
                if (!SlimefunFrozenRewardCatalog.validId(line.id())) {
                    shapeFailures.add(SlimefunRewardFailure.INVALID_ID);
                    continue;
                }
                if (line.quantity() < SlimefunRewardEligibility.MIN_QUANTITY
                        || line.quantity() > SlimefunRewardEligibility.MAX_QUANTITY) {
                    shapeFailures.add(SlimefunRewardFailure.INVALID_QUANTITY);
                    continue;
                }
                if (!seenSlimefunIds.add(line.id())) {
                    shapeFailures.add(SlimefunRewardFailure.DUPLICATE_SLIMEFUN_ID);
                    continue;
                }
                slimefunLines.add(line);
            } else if (line.kind() == LineKind.VANILLA_MATERIAL) {
                if (!SlimefunFrozenRewardCatalog.validId(line.id())) {
                    shapeFailures.add(SlimefunRewardFailure.INVALID_ID);
                }
                if (line.quantity() < SlimefunRewardEligibility.MIN_QUANTITY
                        || line.quantity() > SlimefunRewardEligibility.MAX_QUANTITY) {
                    shapeFailures.add(SlimefunRewardFailure.INVALID_QUANTITY);
                }
            } else {
                hasOtherTyped = true;
                if (!SlimefunFrozenRewardCatalog.validId(line.id())) {
                    shapeFailures.add(SlimefunRewardFailure.INVALID_ID);
                }
                if (line.quantity() < SlimefunRewardEligibility.MIN_QUANTITY
                        || line.quantity() > SlimefunRewardEligibility.MAX_QUANTITY) {
                    shapeFailures.add(SlimefunRewardFailure.INVALID_QUANTITY);
                }
            }
        }

        if (!hasSlimefun) {
            if (!shapeFailures.isEmpty()) {
                List<SlimefunRewardFailure> dedup = dedupe(shapeFailures);
                return new GroupVerdict(false, DisplayState.BLOCKED, false, dedup.get(0), dedup, List.of(), 0);
            }
            return new GroupVerdict(false, DisplayState.NOT_APPLICABLE, false, null, List.of(), List.of(), 0);
        }
        if (hasOtherTyped) {
            shapeFailures.add(SlimefunRewardFailure.UNSUPPORTED_TYPED_KIND);
        }
        if (!shapeFailures.isEmpty()) {
            List<SlimefunRewardFailure> dedup = dedupe(shapeFailures);
            return new GroupVerdict(true, DisplayState.BLOCKED, false, dedup.get(0), dedup, List.of(), slimefunLines.size());
        }

        List<CandidateVerdict> verdicts = new ArrayList<>();
        List<SlimefunRewardFailure> groupFailures = new ArrayList<>();
        Map<String, ItemProbe> probeCache = new HashMap<>();
        for (RewardLine line : slimefunLines) {
            ItemProbe probe = probeCache.computeIfAbsent(line.id(), probeId -> safeProbe(itemProbe, probeId));
            CandidateVerdict v = evaluate(new CandidateRequest(line.id(), line.quantity()), player, probe);
            verdicts.add(v);
            if (!v.selectable()) groupFailures.addAll(v.failures());
        }
        if (!groupFailures.isEmpty()) {
            List<SlimefunRewardFailure> dedup = dedupe(groupFailures);
            return new GroupVerdict(true, stateFor(dedup), false, dedup.get(0), dedup, verdicts, slimefunLines.size());
        }
        return new GroupVerdict(true, DisplayState.ELIGIBLE, true, null, List.of(), verdicts, slimefunLines.size());
    }

    /**
     * Read-only preview over tier options. No ledger write, no token, no cached authority.
     * Called again inside the existing transaction before freezing the selected option.
     */
    public PreviewResult preview(List<GroupRequest> options, PlayerProbe player, Function<String, ItemProbe> itemProbe) {
        if (options == null || options.isEmpty()) return new PreviewResult(List.of());
        Map<String, ItemProbe> probeCache = new HashMap<>();
        Function<String, ItemProbe> cached = probeId -> probeCache.computeIfAbsent(probeId, id -> safeProbe(itemProbe, id));
        List<OptionPreview> out = new ArrayList<>();
        for (GroupRequest option : options) {
            if (option == null) {
                out.add(new OptionPreview("", blockedGroup(SlimefunRewardFailure.GROUP_EMPTY)));
                continue;
            }
            GroupVerdict gv = evaluateGroup(option, player, cached);
            out.add(new OptionPreview(option.optionId() == null ? "" : option.optionId(), gv));
        }
        return new PreviewResult(out);
    }

    private static ItemProbe safeProbe(Function<String, ItemProbe> itemProbe, String id) {
        if (itemProbe == null) return ItemProbe.notFound();
        try {
            ItemProbe p = itemProbe.apply(id);
            return p == null ? ItemProbe.notFound() : p;
        } catch (RuntimeException | LinkageError ex) {
            return ItemProbe.notFound();
        }
    }

    private static CandidateVerdict verdict(
            String id, int qty, int minEra,
            List<SlimefunRewardFailure> failures, String effectiveResearchKey) {
        List<SlimefunRewardFailure> dedup = dedupe(failures);
        DisplayState state = stateFor(dedup);
        boolean selectable = dedup.isEmpty();
        SlimefunRewardFailure primary = dedup.isEmpty() ? null : dedup.get(0);
        return new CandidateVerdict(id, qty, minEra, state, selectable, primary, dedup, effectiveResearchKey);
    }

    private static GroupVerdict blockedGroup(SlimefunRewardFailure failure) {
        return new GroupVerdict(true, DisplayState.BLOCKED, false, failure, List.of(failure), List.of(), 0);
    }

    private static List<SlimefunRewardFailure> dedupe(List<SlimefunRewardFailure> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        return List.copyOf(new LinkedHashSet<>(raw));
    }

    private static DisplayState stateFor(List<SlimefunRewardFailure> failures) {
        if (failures == null || failures.isEmpty()) return DisplayState.ELIGIBLE;
        boolean hasPending = false;
        for (SlimefunRewardFailure failure : failures) {
            if (!failure.isPendingRecheck()) return DisplayState.BLOCKED;
            hasPending = true;
        }
        return hasPending ? DisplayState.PENDING_RECHECK : DisplayState.BLOCKED;
    }
}
