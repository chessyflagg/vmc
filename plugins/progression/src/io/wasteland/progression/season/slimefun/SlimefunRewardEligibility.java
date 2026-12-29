package io.wasteland.progression.season.slimefun;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Pure, read-only eligibility models for Slimefun rewards.
 *
 * <p>This class contains NO ledger, receipt, command, inventory, economy or token logic.
 * A verdict is an ephemeral decision only; the existing atomic reward transaction must
 * re-run the resolver at freeze/grant time and must never persist or accept a
 * client-supplied verdict as a grant token.</p>
 */
public final class SlimefunRewardEligibility {
    private SlimefunRewardEligibility() {}

    public static final int MIN_QUANTITY = 1;
    /** Upper bound for one Slimefun reward line; adapter additionally enforces the material max stack size. */
    public static final int MAX_QUANTITY = 64;
    public static final int MAX_GROUP_LINES = 16;
    public static final int MIN_ERA = 0;
    public static final int MAX_ERA = 3;

    public enum DisplayState {
        /** All checks passed for every Slimefun line; eligible for the existing transaction to freeze. */
        ELIGIBLE,
        /** Not selectable now, but the condition is transient/unknown; UI shows 待核对. */
        PENDING_RECHECK,
        /** Permanently not selectable under the frozen evidence/runtime state. */
        BLOCKED,
        /** Group contains no Slimefun entry; existing vanilla logic owns that option. */
        NOT_APPLICABLE
    }

    public record SettlementContext(int frozenEra, String slimefunVersion) {
        public SettlementContext {
            if (frozenEra < MIN_ERA || frozenEra > MAX_ERA) {
                throw new IllegalArgumentException("invalid frozen settlement era: " + frozenEra);
            }
            if (slimefunVersion == null || slimefunVersion.isBlank()) {
                throw new IllegalArgumentException("slimefunVersion required");
            }
        }
    }

    /** Runtime snapshot for one player. Populated only on the Bukkit main thread for an online player. */
    public record PlayerProbe(
            boolean mainThread,
            boolean online,
            boolean slimefunAvailable,
            boolean worldAvailable,
            boolean profileLoaded) {
        public static PlayerProbe offline() {
            return new PlayerProbe(true, false, false, false, false);
        }
    }

    /**
     * Runtime snapshot for one Slimefun item ID.
     * {@code templateIdentityValid} means {@code item.getItem()} was a {@code SlimefunItemStack}
     * with exact {@code getItemId()} and {@code SlimefunItem.getByItem(template)} mapped back to
     * the same Slimefun item ID. Vanilla lookalike Material stacks must never make this true.
     */
    public record ItemProbe(
            boolean found,
            boolean disabled,
            boolean disabledInWorld,
            boolean templateIdentityValid,
            int maxStackSize,
            boolean researchPresent,
            String researchKey,
            Long researchId,
            boolean researchUnlocked,
            boolean researchReadable) {
        public ItemProbe {
            if (maxStackSize < 0) maxStackSize = 0;
            if (!researchPresent) {
                researchKey = null;
                researchId = null;
                researchUnlocked = false;
            }
        }

        public static ItemProbe notFound() {
            return new ItemProbe(false, false, false, false, 0, false, null, null, false, true);
        }
    }

    public record CandidateRequest(String slimefunId, int quantity) {}

    /** Ephemeral eligibility result. Deliberately carries no token, nonce or grant authority. */
    public record CandidateVerdict(
            String slimefunId,
            int quantity,
            int minEra,
            DisplayState displayState,
            boolean selectable,
            SlimefunRewardFailure primaryFailure,
            List<SlimefunRewardFailure> failures,
            String effectiveResearchKey) {
        public CandidateVerdict {
            failures = failures == null ? List.of() : List.copyOf(failures);
        }

        public boolean hasFailure(SlimefunRewardFailure failure) {
            return failures.contains(failure);
        }
    }

    public enum LineKind { SLIMEFUN_ITEM, VANILLA_MATERIAL, OTHER_TYPED }

    /** One reward line inside a chapter choice/lot. Kind is explicit; SF IDs are never guessed from Material. */
    public record RewardLine(LineKind kind, String id, int quantity) {}

    public record GroupRequest(String optionId, List<RewardLine> lines) {
        public GroupRequest {
            lines = lines == null ? null : Collections.unmodifiableList(new ArrayList<>(lines));
        }
    }

    public record GroupVerdict(
            boolean applicable,
            DisplayState displayState,
            boolean selectable,
            SlimefunRewardFailure primaryFailure,
            List<SlimefunRewardFailure> failures,
            List<CandidateVerdict> slimefunVerdicts,
            int slimefunLineCount) {
        public GroupVerdict {
            failures = failures == null ? List.of() : List.copyOf(failures);
            slimefunVerdicts = slimefunVerdicts == null ? List.of() : List.copyOf(slimefunVerdicts);
        }

        public boolean hasFailure(SlimefunRewardFailure failure) {
            return failures.contains(failure);
        }
    }

    public record OptionPreview(String optionId, GroupVerdict verdict) {}

    /**
     * Preview is purely informational and short-lived. It contains no token and writes nothing.
     * {@link #eligibleOptionIds()} only lists options that passed all Slimefun checks; a pending
     * or blocked option never removes other eligible options or vanilla options.
     */
    public record PreviewResult(List<OptionPreview> options) {
        public PreviewResult {
            options = options == null ? List.of() : List.copyOf(options);
        }

        public List<String> eligibleOptionIds() {
            List<String> out = new ArrayList<>();
            for (OptionPreview p : options) {
                if (p.verdict().selectable() && p.verdict().displayState() == DisplayState.ELIGIBLE) {
                    out.add(p.optionId());
                }
            }
            return List.copyOf(out);
        }

        public List<String> pendingOptionIds() {
            List<String> out = new ArrayList<>();
            for (OptionPreview p : options) {
                if (p.verdict().displayState() == DisplayState.PENDING_RECHECK) out.add(p.optionId());
            }
            return List.copyOf(out);
        }

        public List<String> blockedOptionIds() {
            List<String> out = new ArrayList<>();
            for (OptionPreview p : options) {
                if (p.verdict().displayState() == DisplayState.BLOCKED) out.add(p.optionId());
            }
            return List.copyOf(out);
        }

        public List<String> notApplicableOptionIds() {
            List<String> out = new ArrayList<>();
            for (OptionPreview p : options) {
                if (p.verdict().displayState() == DisplayState.NOT_APPLICABLE) out.add(p.optionId());
            }
            return List.copyOf(out);
        }
    }

    /**
     * Observed identity of an ItemStack before/after clone. Pure data used to verify that a clone
     * kept the exact Slimefun ID and quantity rather than collapsing to a vanilla Material.
     */
    public record StackIdentity(
            boolean slimefunItemStack,
            String itemId,
            String slimefunLookupId,
            String materialName,
            int amount) {
        public static StackIdentity vanillaOnly(String materialName, int amount) {
            return new StackIdentity(false, null, null, materialName, amount);
        }
    }

    public record CloneCheck(boolean ok, SlimefunRewardFailure primaryFailure, List<SlimefunRewardFailure> failures) {
        public CloneCheck {
            failures = failures == null ? List.of() : List.copyOf(failures);
        }
    }

    /**
     * Verifies that the pre-clone template and post-clone stack both keep the exact expected
     * Slimefun identity/material and that the clone amount equals the requested quantity.
     */
    public static CloneCheck verifyClone(StackIdentity before, String expectedId, StackIdentity after, int expectedQty) {
        List<SlimefunRewardFailure> failures = new ArrayList<>();
        boolean expectedIdOk = SlimefunFrozenRewardCatalog.validId(expectedId);
        boolean beforeOk = before != null
                && before.slimefunItemStack()
                && expectedIdOk
                && expectedId.equals(before.itemId())
                && expectedId.equals(before.slimefunLookupId())
                && before.materialName() != null
                && !before.materialName().isBlank()
                && before.amount() > 0;
        boolean afterOk = after != null
                && after.slimefunItemStack()
                && expectedIdOk
                && expectedId.equals(after.itemId())
                && expectedId.equals(after.slimefunLookupId())
                && after.materialName() != null
                && !after.materialName().isBlank()
                && beforeOk
                && Objects.equals(before.materialName(), after.materialName());
        if (!beforeOk || !afterOk) failures.add(SlimefunRewardFailure.CLONE_IDENTITY_MISMATCH);
        if (expectedQty < MIN_QUANTITY || expectedQty > MAX_QUANTITY
                || after == null || after.amount() != expectedQty) {
            failures.add(SlimefunRewardFailure.CLONE_AMOUNT_MISMATCH);
        }
        if (failures.isEmpty()) {
            return new CloneCheck(true, null, List.of());
        }
        return new CloneCheck(false, failures.get(0), List.copyOf(failures));
    }
}
