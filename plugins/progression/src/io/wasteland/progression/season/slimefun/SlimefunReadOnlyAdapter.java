package io.wasteland.progression.season.slimefun;

import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerProfile;
import io.github.thebusybiscuit.slimefun4.api.researches.Research;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.FrozenCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.FrozenApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CloneCheck;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.DisplayState;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.ItemProbe;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.PlayerProbe;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.PreviewResult;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.RewardLine;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.SettlementContext;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.StackIdentity;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Actual read-only Slimefun Legacy4.1.86 adapter for reward eligibility.
 *
 * <p>Verified direct API only (no reflection): {@code SlimefunItem.getById(String)},
 * {@code getItem()}, {@code getResearch()}, {@code isDisabled()}, {@code isDisabledIn(World)},
 * {@code SlimefunItem.getByItem(ItemStack)}, {@code PlayerProfile.find(OfflinePlayer)},
 * {@code hasUnlocked(Research)}, {@code Research.getKey()}, {@code Research.getID()},
 * {@code SlimefunItemStack.clone()} and {@code getItemId()}.</p>
 *
 * <p>Safety boundaries:
 * <ul>
 *   <li>Only called on the Bukkit primary thread for a genuinely online player; otherwise
 *       it returns fail-closed probes and never touches Slimefun/PlayerProfile.</li>
 *   <li>Strictly read-only: no research unlock, no inventory access/mutation, no command,
 *       no ledger/receipt write, no configuration/UI wiring and no external call.</li>
 *   <li>{@link #prepareGroup(Player, GroupRequest)} re-runs all eligibility checks, builds
 *       cloned ItemStacks and verifies exact Slimefun ID/material/quantity before/after clone.
 *       Returned stacks are only inputs for the existing atomic reward transaction.</li>
 *   <li>The adapter never issues a grant token; callers must freeze the final choice inside
 *       the existing transaction and call this adapter again rather than caching a preview.</li>
 * </ul>
 * </p>
 */
public final class SlimefunReadOnlyAdapter {
    private final JavaPlugin plugin;
    private final SlimefunRewardEligibilityResolver resolver;

    /**
     * @param catalog frozen whitelist snapshot (may be null -> fail closed as CATALOG_MISSING)
     * @param approval frozen Root approval (may be null -> fail closed as APPROVAL_MISSING)
     * @param settlement frozen settlement era + actual installed Slimefun version (never player input)
     */
    public SlimefunReadOnlyAdapter(
            JavaPlugin plugin,
            FrozenCatalog catalog,
            FrozenApproval approval,
            SettlementContext settlement) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.resolver = new SlimefunRewardEligibilityResolver(catalog, approval, Objects.requireNonNull(settlement, "settlement"));
    }

    public SlimefunRewardEligibilityResolver resolver() {
        return resolver;
    }

    /** Reads the installed Slimefun plugin version for comparison with the frozen approval. */
    public String installedSlimefunVersion() {
        try {
            Plugin slimefun = plugin.getServer().getPluginManager().getPlugin("Slimefun");
            if (slimefun == null || !slimefun.isEnabled() || slimefun.getPluginMeta() == null) return "";
            String version = slimefun.getPluginMeta().getVersion();
            return version == null ? "" : version;
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** Main-thread-only, online-only player probe. No database/profile load is attempted. */
    public PlayerProbe probePlayer(Player player) {
        if (!Bukkit.isPrimaryThread()) {
            return new PlayerProbe(false, false, false, false, false);
        }
        if (player == null || !player.isOnline()) {
            return new PlayerProbe(true, false, false, false, false);
        }
        boolean slimefunAvailable;
        try {
            slimefunAvailable = plugin.getServer().getPluginManager().isPluginEnabled("Slimefun") && SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(installedSlimefunVersion()) && resolver.settlement().slimefunVersion().equals(installedSlimefunVersion());
        } catch (RuntimeException | LinkageError ex) {
            slimefunAvailable = false;
        }
        boolean worldAvailable = false;
        try {
            worldAvailable = player.getWorld() != null;
        } catch (RuntimeException | LinkageError ex) {
            worldAvailable = false;
        }
        boolean profileLoaded = false;
        if (slimefunAvailable) {
            try {
                // Verified: PlayerProfile.find only inspects the already-loaded profiles map.
                profileLoaded = PlayerProfile.find(player).isPresent();
            } catch (RuntimeException | LinkageError ex) {
                profileLoaded = false;
            }
        }
        return new PlayerProbe(true, true, slimefunAvailable, worldAvailable, profileLoaded);
    }

    /**
     * Read-only probe of one Slimefun item for the given online main-thread player.
     * Never returns or exposes an ItemStack from this method.
     */
    public ItemProbe probeItem(Player player, String id) {
        if (!Bukkit.isPrimaryThread()) return ItemProbe.notFound();
        if (player == null || !player.isOnline()) return ItemProbe.notFound();
        if (!SlimefunFrozenRewardCatalog.validId(id)) return ItemProbe.notFound();
        boolean slimefunAvailable;
        try {
            slimefunAvailable = plugin.getServer().getPluginManager().isPluginEnabled("Slimefun") && SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(installedSlimefunVersion()) && resolver.settlement().slimefunVersion().equals(installedSlimefunVersion());
        } catch (RuntimeException | LinkageError ex) {
            slimefunAvailable = false;
        }
        if (!slimefunAvailable) return ItemProbe.notFound();

        SlimefunItem item;
        try {
            item = SlimefunItem.getById(id);
        } catch (RuntimeException | LinkageError ex) {
            return ItemProbe.notFound();
        }
        if (item == null) return ItemProbe.notFound();

        boolean disabled = false;
        boolean disabledInWorld = false;
        boolean templateIdentityValid = false;
        int maxStackSize = 0;
        try {
            disabled = item.isDisabled();
            World world = player.getWorld();
            disabledInWorld = world == null || item.isDisabledIn(world);
            ItemStack template = item.getItem();
            if (template != null) {
                Material material = template.getType();
                if (material != null && !material.isAir() && template.getAmount() > 0) {
                    maxStackSize = Math.max(0, material.getMaxStackSize());
                    if (template instanceof SlimefunItemStack sfStack && id.equals(sfStack.getItemId())) {
                        SlimefunItem byItem = SlimefunItem.getByItem(template);
                        if (byItem != null && id.equals(byItem.getId())) {
                            templateIdentityValid = true;
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            templateIdentityValid = false;
            maxStackSize = 0;
        }

        Research research;
        try {
            research = item.getResearch();
        } catch (RuntimeException | LinkageError ex) {
            // Unknown research mapping/state -> fail closed as pending recheck.
            return new ItemProbe(true, disabled, disabledInWorld, templateIdentityValid, maxStackSize,
                    true, null, null, false, false);
        }
        if (research == null) {
            return new ItemProbe(true, disabled, disabledInWorld, templateIdentityValid, maxStackSize,
                    false, null, null, false, true);
        }

        String researchKey = null;
        Long researchId = null;
        boolean researchReadable = true;
        try {
            Object keyObj = research.getKey();
            researchKey = keyObj == null ? null : String.valueOf(keyObj);
            long rawId = research.getID();
            researchId = Long.valueOf(rawId);
        } catch (RuntimeException | LinkageError ex) {
            researchKey = null;
            researchId = null;
            researchReadable = false;
        }
        boolean researchUnlocked = false;
        if (researchReadable) {
            try {
                Optional<PlayerProfile> profileOpt = PlayerProfile.find(player);
                if (profileOpt.isPresent()) {
                    try {
                        researchUnlocked = profileOpt.get().hasUnlocked(research);
                    } catch (RuntimeException | LinkageError ex) {
                        researchReadable = false;
                    }
                }
            } catch (RuntimeException | LinkageError ex) {
                researchReadable = false;
            }
        }
        return new ItemProbe(true, disabled, disabledInWorld, templateIdentityValid, maxStackSize,
                true, researchKey, researchId, researchUnlocked, researchReadable);
    }

    /** Re-runs all eligibility checks for one candidate against the live server state. */
    public CandidateVerdict evaluate(Player player, CandidateRequest request) {
        PlayerProbe playerProbe = probePlayer(player);
        ItemProbe itemProbe = ItemProbe.notFound();
        if (playerProbe.mainThread() && playerProbe.online() && playerProbe.slimefunAvailable()
                && playerProbe.worldAvailable() && request != null
                && SlimefunFrozenRewardCatalog.validId(request.slimefunId())) {
            itemProbe = probeItem(player, request.slimefunId());
        }
        return resolver.evaluate(request, playerProbe, itemProbe);
    }

    /** Re-runs atomic group eligibility (all Slimefun lines must pass together). */
    public GroupVerdict evaluateGroup(Player player, GroupRequest request) {
        PlayerProbe playerProbe = probePlayer(player);
        return resolver.evaluateGroup(request, playerProbe, id -> probeItem(player, id));
    }

    /** Read-only display preview; carries no token and writes nothing. */
    public PreviewResult preview(Player player, List<GroupRequest> options) {
        PlayerProbe playerProbe = probePlayer(player);
        return resolver.preview(options, playerProbe, id -> probeItem(player, id));
    }

    public record PreparedStack(String slimefunId, int quantity, ItemStack stack) {}

    public record PreparedPackage(
            boolean prepared,
            GroupVerdict verdict,
            List<PreparedStack> stacks,
            SlimefunRewardFailure failure) {
        public PreparedPackage {
            stacks = stacks == null ? List.of() : List.copyOf(stacks);
        }
    }

    private record CloneResult(boolean ok, ItemStack stack, SlimefunRewardFailure failure) {
        static CloneResult fail(SlimefunRewardFailure failure) {
            return new CloneResult(false, null, failure);
        }

        static CloneResult success(ItemStack stack) {
            return new CloneResult(true, stack, null);
        }
    }

    /**
     * Re-verifies the whole group against live state and prepares cloned ItemStacks for the
     * existing atomic transaction. No inventory slot is read or written. If any Slimefun line
     * fails eligibility or clone verification, NO stack is returned (all-or-nothing).
     */
    public PreparedPackage prepareGroup(Player player, GroupRequest request) {
        PlayerProbe playerProbe = probePlayer(player);
        GroupVerdict verdict = resolver.evaluateGroup(request, playerProbe, id -> probeItem(player, id));
        if (!verdict.selectable()) {
            return new PreparedPackage(false, verdict, List.of(), verdict.primaryFailure());
        }
        List<PreparedStack> prepared = new ArrayList<>();
        for (RewardLine line : request.lines()) {
            if (line.kind() != LineKind.SLIMEFUN_ITEM) continue;
            CloneResult result = cloneVerified(player, line.id(), line.quantity());
            if (!result.ok()) {
                return new PreparedPackage(false, verdict, List.of(), result.failure());
            }
            prepared.add(new PreparedStack(line.id(), line.quantity(), result.stack()));
        }
        // Final live recheck after cloning; if anything changed, discard the whole package.
        PlayerProbe finalPlayerProbe = probePlayer(player);
        GroupVerdict finalVerdict = resolver.evaluateGroup(request, finalPlayerProbe, id -> probeItem(player, id));
        if (!finalVerdict.selectable()) {
            return new PreparedPackage(false, finalVerdict, List.of(), finalVerdict.primaryFailure());
        }
        return new PreparedPackage(true, finalVerdict, List.copyOf(prepared), null);
    }

    /**
     * Builds one verified clone for a Slimefun ID/quantity. Does not touch any inventory.
     * Verifies identity via SlimefunItemStack.getItemId and SlimefunItem.getByItem both
     * before and after clone, and checks the cloned amount exactly.
     */
    private CloneResult cloneVerified(Player player, String id, int quantity) {
        if (!Bukkit.isPrimaryThread()) return CloneResult.fail(SlimefunRewardFailure.NOT_MAIN_THREAD);
        if (player == null || !player.isOnline()) return CloneResult.fail(SlimefunRewardFailure.PLAYER_OFFLINE);
        if (!SlimefunFrozenRewardCatalog.validId(id)) return CloneResult.fail(SlimefunRewardFailure.INVALID_ID);
        if (quantity < SlimefunRewardEligibility.MIN_QUANTITY
                || quantity > SlimefunRewardEligibility.MAX_QUANTITY) {
            return CloneResult.fail(SlimefunRewardFailure.INVALID_QUANTITY);
        }
        boolean slimefunAvailable;
        try {
            slimefunAvailable = plugin.getServer().getPluginManager().isPluginEnabled("Slimefun") && SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(installedSlimefunVersion()) && resolver.settlement().slimefunVersion().equals(installedSlimefunVersion());
        } catch (RuntimeException | LinkageError ex) {
            slimefunAvailable = false;
        }
        if (!slimefunAvailable) return CloneResult.fail(SlimefunRewardFailure.SLIMEFUN_UNAVAILABLE);

        SlimefunItem item;
        try {
            item = SlimefunItem.getById(id);
        } catch (RuntimeException | LinkageError ex) {
            return CloneResult.fail(SlimefunRewardFailure.ITEM_NOT_REGISTERED);
        }
        if (item == null) return CloneResult.fail(SlimefunRewardFailure.ITEM_NOT_REGISTERED);

        ItemStack template;
        int maxStackSize;
        try {
            if (item.isDisabled()) return CloneResult.fail(SlimefunRewardFailure.ITEM_DISABLED);
            World world = player.getWorld();
            if (world == null || item.isDisabledIn(world)) {
                return CloneResult.fail(SlimefunRewardFailure.WORLD_DISABLED);
            }
            template = item.getItem();
            if (template == null) return CloneResult.fail(SlimefunRewardFailure.ITEM_IDENTITY_MISMATCH);
            Material material = template.getType();
            if (material == null || material.isAir() || template.getAmount() <= 0) {
                return CloneResult.fail(SlimefunRewardFailure.ITEM_IDENTITY_MISMATCH);
            }
            maxStackSize = Math.max(0, material.getMaxStackSize());
        } catch (RuntimeException | LinkageError ex) {
            return CloneResult.fail(SlimefunRewardFailure.ITEM_IDENTITY_MISMATCH);
        }
        if (maxStackSize > 0 && quantity > maxStackSize) {
            return CloneResult.fail(SlimefunRewardFailure.INVALID_QUANTITY);
        }

        StackIdentity before = identityOf(template);
        ItemStack clone;
        try {
            clone = template.clone();
            if (clone == null) return CloneResult.fail(SlimefunRewardFailure.CLONE_IDENTITY_MISMATCH);
            clone.setAmount(quantity);
        } catch (RuntimeException | LinkageError ex) {
            return CloneResult.fail(SlimefunRewardFailure.CLONE_IDENTITY_MISMATCH);
        }
        StackIdentity after = identityOf(clone);
        CloneCheck check = SlimefunRewardEligibility.verifyClone(before, id, after, quantity);
        if (!check.ok()) {
            return CloneResult.fail(check.primaryFailure());
        }
        return CloneResult.success(clone);
    }

    private static StackIdentity identityOf(ItemStack stack) {
        if (stack == null) return new StackIdentity(false, null, null, null, 0);
        try {
            Material material = stack.getType();
            if (material == null || material.isAir()) {
                return new StackIdentity(false, null, null, null, 0);
            }
            boolean isSlimefunStack = stack instanceof SlimefunItemStack;
            String itemId = isSlimefunStack ? ((SlimefunItemStack) stack).getItemId() : null;
            String lookupId = null;
            try {
                SlimefunItem byItem = SlimefunItem.getByItem(stack);
                if (byItem != null) lookupId = byItem.getId();
            } catch (RuntimeException | LinkageError ex) {
                lookupId = null;
            }
            return new StackIdentity(isSlimefunStack, itemId, lookupId, material.name(), stack.getAmount());
        } catch (RuntimeException | LinkageError ex) {
            return new StackIdentity(false, null, null, null, 0);
        }
    }
}
