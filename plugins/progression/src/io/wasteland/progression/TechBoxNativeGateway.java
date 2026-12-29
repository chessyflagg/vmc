package io.wasteland.progression;

import io.wasteland.progression.season.SeasonLedger.SlimefunChoiceContext;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.NativePackageGateway;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PackageResult;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.Preparation;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PreparedPlan;
import io.wasteland.progression.season.TechBoxClaimCoordinator;
import io.wasteland.progression.season.TechBoxRewardModels.BoxItem;
import io.wasteland.progression.season.TechBoxRewardModels.BoxLine;
import io.wasteland.progression.season.TechBoxRewardModels.Category;
import io.wasteland.progression.season.TechBoxRewardModels.ClaimContext;
import io.wasteland.progression.season.TechBoxRewardModels.DeliveryContext;
import io.wasteland.progression.season.TechBoxRewardModels.FrozenTechBox;
import io.wasteland.progression.season.TechBoxRewardModels.TechBoxResult;
import io.wasteland.progression.season.slimefun.SlimefunReadOnlyAdapter;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.CandidateVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.DisplayState;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Bukkit/Slimefun native adapter for {@link TechBoxClaimCoordinator.BoxGateway}.
 *
 * <p>Safety boundaries:
 * <ul>
 *   <li>{@link #probeEligibility} re-runs the real {@link SlimefunReadOnlyAdapter} for each frozen
 *       SF candidate on the main thread, so era/approval/registry/template/personal research are
 *       enforced live. No research is ever unlocked and no item is written in this phase.</li>
 *   <li>SF-containing rolled results reuse the existing {@link SlimefunNativePackageGateway}
 *       (single mixed-package write + saveData + readback proof). Pure vanilla results use the
 *       same snapshot -> staged full-package write -> saveData -> readback atomic pattern.</li>
 *   <li>prepare() is read-only; commitOnce() is single-use and never retries or touches ledgers.</li>
 * </ul>
 * </p>
 */
final class TechBoxNativeGateway implements TechBoxClaimCoordinator.BoxGateway {

    private static final class BoxPlan implements PreparedPlan {
        final String code;
        final boolean slimefun;
        final SlimefunChoiceContext sfContext;
        final PreparedPlan innerSfPlan;
        final ItemStack[] snapshot;
        final ItemStack[] staged;
        final List<ItemStack> packageStacks;
        final AtomicBoolean used = new AtomicBoolean(false);

        BoxPlan(String code, boolean slimefun, SlimefunChoiceContext sfContext, PreparedPlan innerSfPlan,
                ItemStack[] snapshot, ItemStack[] staged, List<ItemStack> packageStacks) {
            this.code = code;
            this.slimefun = slimefun;
            this.sfContext = sfContext;
            this.innerSfPlan = innerSfPlan;
            this.snapshot = snapshot;
            this.staged = staged;
            this.packageStacks = packageStacks == null ? List.of() : List.copyOf(packageStacks);
        }
    }

    private final JavaPlugin plugin;
    private final Player player;
    private final boolean authorized;
    private final Predicate<UUID> identityAllowed;
    private final SlimefunNativePackageGateway sfGateway;

    private TechBoxNativeGateway(JavaPlugin plugin, Player player, boolean authorized,
                                 Predicate<UUID> identityAllowed, SlimefunNativePackageGateway sfGateway) {
        this.plugin = plugin;
        this.player = player;
        this.authorized = authorized;
        this.identityAllowed = identityAllowed;
        this.sfGateway = sfGateway;
    }

    static TechBoxNativeGateway forPlayer(JavaPlugin plugin, Player player, boolean authorized,
                                          Predicate<UUID> identityAllowed) {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(identityAllowed, "identityAllowed");
        SlimefunNativePackageGateway sf = SlimefunNativePackageGateway.forPlayer(
                plugin, player, authorized, identityAllowed);
        return new TechBoxNativeGateway(plugin, player, authorized, identityAllowed, sf);
    }

    @Override
    public TechBoxClaimCoordinator.Eligibility probeEligibility(ClaimContext ctx) {
        try {
            String fail = validatePlayer(ctx);
            if (fail != null) return TechBoxClaimCoordinator.Eligibility.failure(fail);
            FrozenTechBox spec = ctx.spec();
            for (int qty : spec.fallbackVanilla().values()) {
                if (qty < 1 || qty > 64) {
                    return TechBoxClaimCoordinator.Eligibility.failure("冻结盲盒原版保底数量无效");
                }
            }
            for (var e : spec.fallbackVanilla().entrySet()) {
                if (!NativeSeasonRewardService.isValidNativeMaterial(e.getKey())) {
                    return TechBoxClaimCoordinator.Eligibility.failure(
                            "冻结盲盒原版保底物品在当前服务端无效: " + e.getKey());
                }
            }
            SlimefunReadOnlyAdapter adapter = null;
            List<BoxItem> eligible = new ArrayList<>();
            for (Category category : Category.values()) {
                for (BoxItem item : spec.items(category)) {
                    if (item.kind() == LineKind.VANILLA_MATERIAL) {
                        if (!NativeSeasonRewardService.isValidNativeMaterial(item.id())) {
                            return TechBoxClaimCoordinator.Eligibility.failure(
                                    "冻结盲盒原版候选在当前服务端无效: " + item.id());
                        }
                        eligible.add(item);
                    } else {
                        if (adapter == null) {
                            adapter = new SlimefunReadOnlyAdapter(
                                    plugin, spec.catalog(), spec.approval(), spec.settlement());
                        }
                        try {
                            CandidateVerdict verdict = adapter.evaluate(player,
                                    new CandidateRequest(item.id(), item.qty()));
                            if (verdict != null && verdict.selectable()
                                    && verdict.displayState() == DisplayState.ELIGIBLE) {
                                eligible.add(item);
                            }
                        } catch (RuntimeException | LinkageError ignored) {
                            // Fail closed for this SF candidate only; never unlock research or guess.
                        }
                    }
                }
            }
            // Require space for every possible result before the random draw: full inventories cannot bias the pool.
            int slots=0;
            for(var entry:spec.fallbackVanilla().entrySet()) {
                Material material=Material.matchMaterial(entry.getKey());
                if(material==null) return TechBoxClaimCoordinator.Eligibility.failure("原版保底物品无效");
                slots+=(entry.getValue()+material.getMaxStackSize()-1)/material.getMaxStackSize();
            }
            for(BoxItem candidate:eligible) slots=Math.max(slots,candidate.qty());
            int empty=0;
            for(ItemStack stack:player.getInventory().getStorageContents()) if(isEmptySlot(stack)) empty++;
            if(empty<slots) return TechBoxClaimCoordinator.Eligibility.failure("背包空位不足：请先空出"+slots+"格，尚未抽取");
            return TechBoxClaimCoordinator.Eligibility.of(eligible);
        } catch (RuntimeException | LinkageError ex) {
            return TechBoxClaimCoordinator.Eligibility.failure(
                    "盲盒资格预检异常 " + ex.getClass().getSimpleName());
        }
    }

    @Override
    public TechBoxClaimCoordinator.Preparation prepare(DeliveryContext ctx) {
        try {
            String fail = validatePlayer(ctx.claim());
            if (fail != null) return TechBoxClaimCoordinator.Preparation.notPrepared(fail);
            TechBoxResult result = ctx.result();
            if (result.hasSlimefun()) {
                SlimefunChoiceContext sfCtx;
                try {
                    sfCtx = ctx.claim().slimefunChoiceContext(result);
                } catch (RuntimeException ex) {
                    return TechBoxClaimCoordinator.Preparation.notPrepared(
                            "科技盲盒结果绑定失败: " + ex.getClass().getSimpleName());
                }
                Preparation sfPrep = sfGateway.prepare(sfCtx);
                if (sfPrep == null || !sfPrep.prepared() || sfPrep.plan() == null
                        || sfPrep.context() == null || !sfCtx.equals(sfPrep.context())) {
                    String detail = sfPrep == null ? "null preparation" : sfPrep.detail();
                    return TechBoxClaimCoordinator.Preparation.notPrepared("科技结果实时预检未通过"
                            + (detail == null || detail.isBlank() ? "" : ": " + detail));
                }
                BoxPlan plan = new BoxPlan(ctx.code(), true, sfCtx, sfPrep.plan(), null, null, null);
                return new TechBoxClaimCoordinator.Preparation(true, plan, ctx, "科技盲盒混合包已预检（未写入）");
            }
            List<ItemStack> packageStacks = buildVanillaStacks(result);
            if (packageStacks == null) {
                return TechBoxClaimCoordinator.Preparation.notPrepared("盲盒原版结果行构建失败");
            }
            ItemStack[] original = player.getInventory().getStorageContents();
            if (original == null || original.length == 0) {
                return TechBoxClaimCoordinator.Preparation.notPrepared("无法读取玩家背包");
            }
            int empty = 0;
            for (ItemStack slot : original) if (isEmptySlot(slot)) empty++;
            if (packageStacks.size() > original.length || packageStacks.size() > empty) {
                return TechBoxClaimCoordinator.Preparation.notPrepared("背包空位不足：原版盲盒包需要 "
                        + packageStacks.size() + " 个空位（当前空位 " + empty + "），不丢地、不部分发放");
            }
            ItemStack[] snapshot = deepClone(original);
            ItemStack[] staged = deepClone(original);
            int next = 0;
            for (ItemStack stack : packageStacks) {
                while (next < staged.length && !isEmptySlot(staged[next])) next++;
                if (next >= staged.length) {
                    return TechBoxClaimCoordinator.Preparation.notPrepared("背包空位不足（暂存阶段）");
                }
                staged[next++] = stack.clone();
            }
            BoxPlan plan = new BoxPlan(ctx.code(), false, null, null, snapshot, staged, packageStacks);
            return new TechBoxClaimCoordinator.Preparation(true, plan, ctx, "原版盲盒包已预检并暂存（未写入）");
        } catch (RuntimeException | LinkageError ex) {
            return TechBoxClaimCoordinator.Preparation.notPrepared("盲盒预检异常 " + ex.getClass().getSimpleName());
        }
    }

    @Override
    public PackageResult commitOnce(PreparedPlan plan, DeliveryContext reserved) {
        if (!(plan instanceof BoxPlan p)) return PackageResult.NOT_WRITTEN;
        if (!p.used.compareAndSet(false, true)) return PackageResult.UNCERTAIN;
        try {
            if (reserved == null || !p.code.equals(reserved.code())) return PackageResult.NOT_WRITTEN;
            String fail = validatePlayer(reserved.claim());
            if (fail != null) return PackageResult.NOT_WRITTEN;
            if (p.slimefun != reserved.result().hasSlimefun()) return PackageResult.NOT_WRITTEN;
            if (p.slimefun) {
                SlimefunChoiceContext freshContext;
                try {
                    freshContext = reserved.claim().slimefunChoiceContext(reserved.result());
                } catch (RuntimeException ex) {
                    return PackageResult.NOT_WRITTEN;
                }
                if (!freshContext.equals(p.sfContext)) return PackageResult.NOT_WRITTEN;
                return sfGateway.commitOnce(p.innerSfPlan, p.sfContext);
            }
            ItemStack[] current = player.getInventory().getStorageContents();
            if (current == null || !sameStorage(current, p.snapshot)) return PackageResult.NOT_WRITTEN;
            List<ItemStack> currentPackage = buildVanillaStacks(reserved.result());
            if (currentPackage == null || currentPackage.size() != p.packageStacks.size()) {
                return PackageResult.NOT_WRITTEN;
            }
            for (int i = 0; i < currentPackage.size(); i++) {
                if (!SlimefunNativePackageGateway.strictStackEquals(currentPackage.get(i), p.packageStacks.get(i))) {
                    return PackageResult.NOT_WRITTEN;
                }
            }
            ItemStack[] beforeWrite = player.getInventory().getStorageContents();
            if (beforeWrite == null || !sameStorage(beforeWrite, p.snapshot)) return PackageResult.NOT_WRITTEN;
            player.getInventory().setStorageContents(deepClone(p.staged));
            player.saveData();
            ItemStack[] readback = player.getInventory().getStorageContents();
            if (readback == null || !sameStorage(readback, p.staged)) return PackageResult.UNCERTAIN;
            return PackageResult.SAVED;
        } catch (RuntimeException | LinkageError ex) {
            return PackageResult.UNCERTAIN;
        }
    }

    private String validatePlayer(ClaimContext ctx) {
        if (ctx == null) return "缺少盲盒上下文";
        if (!Bukkit.isPrimaryThread()) return "必须在服务器主线程执行";
        if (!authorized || !identityAllowed.test(player.getUniqueId())) return "领取授权或身份策略校验未通过";
        if (ctx.player() == null || !ctx.player().equals(player.getUniqueId())) return "玩家身份与盲盒回执不一致";
        if (!player.isOnline()) return "玩家不在线";
        if (player.isDead()) return "玩家当前状态不可领取";
        if (player.getGameMode() != GameMode.SURVIVAL) return "仅限生存模式玩家领取";
        if (player.isOp()) return "OP 玩家禁止领取";
        return null;
    }

    private static List<ItemStack> buildVanillaStacks(TechBoxResult result) {
        try {
            List<ItemStack> out = new ArrayList<>();
            for (BoxLine line : result.lines()) {
                if (line.kind() != LineKind.VANILLA_MATERIAL) return null;
                if (!NativeSeasonRewardService.isValidNativeMaterial(line.id())) return null;
                Material material = Material.valueOf(line.id());
                int max = Math.max(1, material.getMaxStackSize());
                int remaining = line.qty();
                while (remaining > 0) {
                    int amount = Math.min(remaining, max);
                    out.add(material == Material.EXPERIENCE_BOTTLE ? TaskExperienceBottle.refined(amount) : new ItemStack(material, amount));
                    remaining -= amount;
                }
            }
            return out.isEmpty() ? null : out;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static boolean isEmptySlot(ItemStack stack) {
        return stack == null || stack.getType() == null || stack.getType().isAir();
    }

    private static ItemStack[] deepClone(ItemStack[] source) {
        ItemStack[] out = new ItemStack[source.length];
        for (int i = 0; i < source.length; i++) out[i] = source[i] == null ? null : source[i].clone();
        return out;
    }

    private static boolean sameStorage(ItemStack[] a, ItemStack[] b) {
        if (a == b) return true;
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (!SlimefunNativePackageGateway.strictStackEquals(a[i], b[i])) return false;
        }
        return true;
    }
}
