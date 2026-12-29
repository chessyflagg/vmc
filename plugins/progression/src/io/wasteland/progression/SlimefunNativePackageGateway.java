package io.wasteland.progression;

import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.wasteland.progression.season.SeasonLedger.SlimefunChoiceContext;
import io.wasteland.progression.season.SeasonPluginGate;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.NativePackageGateway;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PackageResult;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.Preparation;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PreparedPlan;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence.EvidenceLine;
import io.wasteland.progression.season.slimefun.SlimefunReadOnlyAdapter;
import io.wasteland.progression.season.slimefun.SlimefunReadOnlyAdapter.PreparedPackage;
import io.wasteland.progression.season.slimefun.SlimefunReadOnlyAdapter.PreparedStack;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Bukkit/Slimefun bridge for {@link NativePackageGateway}. This is the only production adapter
 * that touches the real player inventory and calls the existing
 * {@link SlimefunReadOnlyAdapter#prepareGroup(Player, io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupRequest)}.
 *
 * <p>Safety boundaries:
 * <ul>
 *   <li>prepare() is read-only: live research/template/clone verification, exact mixed package
 *       staging, complete inventory-space precheck and a deep storage snapshot; zero writes.</li>
 *   <li>commitOnce() is single-use, re-checks player/gate/context/storage, calls the real
 *       prepareGroup again, compares the complete SF clones strictly (including item meta/PDC),
 *       then performs ONE setStorageContents(full mixed package) + saveData() + readback.</li>
 *   <li>Only a successful save and exact readback return SAVED. Any write/save/readback
 *       uncertainty or exception returns UNCERTAIN and is left to the existing manual
 *       reconciliation; there is no retry, no partial write, no ledger write and no grant.</li>
 *   <li>Existing partial stacks are never merged with reward stacks, so a PDC-bearing item can
 *       never be treated as an ordinary material or merged by loose similarity.</li>
 * </ul>
 * </p>
 */
final class SlimefunNativePackageGateway implements NativePackageGateway {

    @FunctionalInterface
    interface PackagePreparer {
        PreparedPackage prepare(Player player, SlimefunChoiceContext context);
    }

    @FunctionalInterface
    interface CloneIdentityVerifier {
        boolean verify(String slimefunId, int quantity, ItemStack stack);
    }

    /** Minimal runtime boundary; production wraps the real Bukkit player, tests use a pure fake. */
    interface GatewayRuntime {
        Player player();
        UUID playerId();
        boolean mainThread();
        boolean online();
        boolean survival();
        boolean op();
        boolean dead();
        boolean isolatedAuthorized();
        ItemStack[] storageContents();
        void setStorageContents(ItemStack[] contents);
        void saveData();
    }

    private record SfClone(String slimefunId, int quantity, ItemStack stack) {}

    private static final class Plan implements PreparedPlan {
        final SlimefunChoiceContext context;
        final String evidenceCode;
        final UUID playerId;
        final ItemStack[] snapshot;
        final ItemStack[] staged;
        final List<SfClone> sfClones;
        final List<ItemStack> vanillaStacks;
        final AtomicBoolean used = new AtomicBoolean(false);

        Plan(SlimefunChoiceContext context, String evidenceCode, UUID playerId,
             ItemStack[] snapshot, ItemStack[] staged,
             List<SfClone> sfClones, List<ItemStack> vanillaStacks) {
            this.context = context;
            this.evidenceCode = evidenceCode;
            this.playerId = playerId;
            this.snapshot = snapshot;
            this.staged = staged;
            this.sfClones = List.copyOf(sfClones);
            this.vanillaStacks = List.copyOf(vanillaStacks);
        }
    }

    private final GatewayRuntime runtime;
    private final PackagePreparer preparer;
    private final CloneIdentityVerifier cloneVerifier;

    static SlimefunNativePackageGateway forPlayer(JavaPlugin plugin, Player player,
                                                  boolean qaTypedRewardsAuthorized) {
        return forPlayer(plugin, player, qaTypedRewardsAuthorized,
                SeasonPluginGate::isQaMutationWhitelistedPlayer);
    }

    /** P3-109 explicit actor-policy overload; QA callers above keep the exact historical whitelist. */
    static SlimefunNativePackageGateway forPlayer(JavaPlugin plugin, Player player,
                                                  boolean authorized, Predicate<UUID> identityAllowed) {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(identityAllowed, "identityAllowed");
        GatewayRuntime runtime = new BukkitGatewayRuntime(player, authorized, identityAllowed);
        PackagePreparer preparer = (p, context) -> {
            SlimefunReadOnlyAdapter adapter = new SlimefunReadOnlyAdapter(
                    plugin, context.catalog(), context.approval(), context.settlement());
            return adapter.prepareGroup(p, context.groupRequest());
        };
        return new SlimefunNativePackageGateway(runtime, preparer,
                SlimefunNativePackageGateway::verifyRealSlimefunClone);
    }

    SlimefunNativePackageGateway(GatewayRuntime runtime, PackagePreparer preparer,
                                 CloneIdentityVerifier cloneVerifier) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.preparer = Objects.requireNonNull(preparer, "preparer");
        this.cloneVerifier = Objects.requireNonNull(cloneVerifier, "cloneVerifier");
    }

    @Override
    public Preparation prepare(SlimefunChoiceContext realContext) {
        try {
            String fail = validateContextAndPlayer(realContext);
            if (fail != null) return Preparation.notPrepared(fail);

            SlimefunFrozenChoiceEvidence evidence = realContext.evidence();
            List<EvidenceLine> sfLines = evidence.slimefunLines();
            List<EvidenceLine> vanillaLines = vanillaLines(evidence);
            for (EvidenceLine line : vanillaLines) {
                if (!NativeSeasonRewardService.isValidNativeMaterial(line.id())) {
                    return Preparation.notPrepared("冻结原版行不是当前服务端有效物品: " + line.id());
                }
            }

            PreparedPackage prepared = preparer.prepare(runtime.player(), realContext);
            if (prepared == null || !prepared.prepared() || prepared.failure() != null) {
                return Preparation.notPrepared("实时研究/模板/资格预检未通过"
                        + (prepared != null && prepared.failure() != null
                        ? ": " + prepared.failure().name() : ""));
            }
            if (!evidence.acceptsGroupVerdict(prepared.verdict())) {
                return Preparation.notPrepared("实时资格结论与冻结证据不匹配");
            }

            List<SfClone> sfClones = verifyPreparedStacks(evidence, prepared.stacks());
            if (sfClones == null || sfClones.size() != sfLines.size()) {
                return Preparation.notPrepared("科技物品克隆数量/ID/数量/当前模板校验未通过");
            }
            List<ItemStack> vanillaStacks = buildVanillaStacks(vanillaLines, TaskExperienceBottle.forHighTier(realContext.chapterId() >= 5 && realContext.tier() == io.wasteland.progression.season.TypedChapterRewardModels.TierQualification.TIER_35));
            if (vanillaStacks == null) return Preparation.notPrepared("原版物品行构建失败");

            List<ItemStack> packageStacks = new ArrayList<>(sfClones.size() + vanillaStacks.size());
            for (SfClone clone : sfClones) packageStacks.add(clone.stack().clone());
            for (ItemStack vanilla : vanillaStacks) packageStacks.add(vanilla.clone());

            ItemStack[] original = runtime.storageContents();
            if (original == null || original.length == 0) {
                return Preparation.notPrepared("无法读取玩家背包");
            }
            int empty = 0;
            for (ItemStack slot : original) {
                if (isEmptySlot(slot)) empty++;
            }
            if (packageStacks.size() > original.length || packageStacks.size() > empty) {
                return Preparation.notPrepared("背包空位不足：完整混合包需要 " + packageStacks.size()
                        + " 个空位（当前空位 " + empty + "），不丢地、不部分发放");
            }

            ItemStack[] snapshot = deepClone(original);
            ItemStack[] staged = deepClone(original);
            int next = 0;
            for (ItemStack stack : packageStacks) {
                while (next < staged.length && !isEmptySlot(staged[next])) next++;
                if (next >= staged.length) {
                    return Preparation.notPrepared("背包空位不足（暂存阶段）");
                }
                staged[next++] = stack.clone();
            }

            Plan plan = new Plan(realContext, evidence.encode(), runtime.playerId(),
                    snapshot, staged, sfClones, vanillaStacks);
            return new Preparation(true, plan, realContext, "完整混合包已预检并暂存（未写入背包）");
        } catch (RuntimeException | LinkageError ex) {
            return Preparation.notPrepared("预检异常 " + ex.getClass().getSimpleName());
        }
    }

    @Override
    public PackageResult commitOnce(PreparedPlan plan, SlimefunChoiceContext reservedContext) {
        if (!(plan instanceof Plan p)) return PackageResult.NOT_WRITTEN;
        if (!p.used.compareAndSet(false, true)) return PackageResult.UNCERTAIN;
        try {
            if (reservedContext == null || !p.context.equals(reservedContext)
                    || !p.evidenceCode.equals(reservedContext.evidence().encode())
                    || !p.playerId.equals(reservedContext.player())) {
                return PackageResult.NOT_WRITTEN;
            }
            String fail = validateContextAndPlayer(reservedContext);
            if (fail != null) return PackageResult.NOT_WRITTEN;

            ItemStack[] current = runtime.storageContents();
            if (current == null || !sameStorage(current, p.snapshot)) {
                return PackageResult.NOT_WRITTEN;
            }

            // Mandatory second live prepareGroup: research, approval, current template and clones.
            PreparedPackage prepared = preparer.prepare(runtime.player(), reservedContext);
            if (prepared == null || !prepared.prepared() || prepared.failure() != null
                    || !reservedContext.evidence().acceptsGroupVerdict(prepared.verdict())) {
                return PackageResult.NOT_WRITTEN;
            }
            List<SfClone> secondClones = verifyPreparedStacks(reservedContext.evidence(), prepared.stacks());
            if (secondClones == null || secondClones.size() != p.sfClones.size()) {
                return PackageResult.NOT_WRITTEN;
            }
            for (int i = 0; i < secondClones.size(); i++) {
                if (!sameSfClone(p.sfClones.get(i), secondClones.get(i))) {
                    return PackageResult.NOT_WRITTEN;
                }
            }
            List<ItemStack> secondVanilla = buildVanillaStacks(vanillaLines(reservedContext.evidence()), TaskExperienceBottle.forHighTier(reservedContext.chapterId() >= 5 && reservedContext.tier() == io.wasteland.progression.season.TypedChapterRewardModels.TierQualification.TIER_35));
            if (secondVanilla == null || secondVanilla.size() != p.vanillaStacks.size()) {
                return PackageResult.NOT_WRITTEN;
            }
            for (int i = 0; i < secondVanilla.size(); i++) {
                if (!strictStackEquals(p.vanillaStacks.get(i), secondVanilla.get(i))) {
                    return PackageResult.NOT_WRITTEN;
                }
            }

            ItemStack[] beforeWrite = runtime.storageContents();
            if (beforeWrite == null || !sameStorage(beforeWrite, p.snapshot)) {
                return PackageResult.NOT_WRITTEN;
            }

            // ONE full mixed-package write, then saveData, then readback. No retry, no split write.
            runtime.setStorageContents(deepClone(p.staged));
            runtime.saveData();
            ItemStack[] readback = runtime.storageContents();
            if (readback == null || !sameStorage(readback, p.staged)) {
                return PackageResult.UNCERTAIN;
            }
            return PackageResult.SAVED;
        } catch (RuntimeException | LinkageError ex) {
            // Any exception/error during recheck/write/save/readback is uncertain; keep IN_FLIGHT for manual reconcile.
            return PackageResult.UNCERTAIN;
        }
    }

    private String validateContextAndPlayer(SlimefunChoiceContext ctx) {
        if (ctx == null) return "缺少真实选奖上下文";
        if (!runtime.mainThread()) return "必须在服务器主线程执行";
        if (!runtime.isolatedAuthorized()) return "隔离授权或白名单校验未通过";
        UUID runtimePlayer = runtime.playerId();
        if (runtimePlayer == null || !runtimePlayer.equals(ctx.player())) {
            return "玩家身份与选奖回执不一致";
        }
        if (!runtime.online()) return "玩家不在线";
        if (runtime.dead()) return "玩家当前状态不可领取";
        if (!runtime.survival()) return "仅限生存模式玩家领取";
        if (runtime.op()) return "OP 玩家禁止领取";
        try {
            ctx.evidence().requireFrozenContext(ctx.catalog(), ctx.approval(), ctx.settlement());
            if (!ctx.receiptId().equals(ctx.evidence().receiptId())
                    || ctx.chapterId() != ctx.evidence().chapterId()
                    || !ctx.player().equals(ctx.evidence().player())
                    || !ctx.choiceId().equals(ctx.evidence().choiceId())) {
                return "选奖上下文与冻结证据绑定不一致";
            }
            if (ctx.evidence().slimefunLines().isEmpty()) return "冻结证据缺少科技物品行";
        } catch (RuntimeException ex) {
            return "冻结审批/目录/结算上下文校验失败: " + ex.getClass().getSimpleName();
        }
        return null;
    }

    private List<SfClone> verifyPreparedStacks(SlimefunFrozenChoiceEvidence evidence,
                                               List<PreparedStack> stacks) {
        List<EvidenceLine> sfLines = evidence.slimefunLines();
        if (stacks == null || stacks.size() != sfLines.size()) return null;
        List<SfClone> out = new ArrayList<>(sfLines.size());
        for (int i = 0; i < sfLines.size(); i++) {
            EvidenceLine line = sfLines.get(i);
            PreparedStack ps = stacks.get(i);
            if (ps == null) return null;
            if (!line.id().equals(ps.slimefunId())) return null;
            if (line.quantity() != ps.quantity()) return null;
            ItemStack stack = ps.stack();
            if (stack == null) return null;
            Material material = stack.getType();
            if (material == null || material.isAir()) return null;
            if (stack.getAmount() != line.quantity()) return null;
            if (!cloneVerifier.verify(line.id(), line.quantity(), stack)) return null;
            out.add(new SfClone(line.id(), line.quantity(), stack.clone()));
        }
        return out;
    }

    private static List<EvidenceLine> vanillaLines(SlimefunFrozenChoiceEvidence evidence) {
        return evidence.lines().stream()
                .filter(l -> l.kind() == LineKind.VANILLA_MATERIAL)
                .toList();
    }

    private static List<ItemStack> buildVanillaStacks(List<EvidenceLine> vanillaLines, TaskExperienceBottle.Tier bottleTier) {
        List<ItemStack> out = new ArrayList<>();
        try {
            for (EvidenceLine line : vanillaLines) {
                if (!NativeSeasonRewardService.isValidNativeMaterial(line.id())) return null;
                Material material = Material.valueOf(line.id());
                int max = Math.max(1, material.getMaxStackSize());
                int remaining = line.quantity();
                while (remaining > 0) {
                    int amount = Math.min(remaining, max);
                    out.add(material == Material.EXPERIENCE_BOTTLE ? TaskExperienceBottle.create(bottleTier, amount) : new ItemStack(material, amount));
                    remaining -= amount;
                }
            }
            return out;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static boolean sameSfClone(SfClone a, SfClone b) {
        return a != null && b != null
                && a.slimefunId().equals(b.slimefunId())
                && a.quantity() == b.quantity()
                && strictStackEquals(a.stack(), b.stack());
    }

    private static boolean verifyRealSlimefunClone(String slimefunId, int quantity, ItemStack stack) {
        if (slimefunId == null || stack == null) return false;
        try {
            if (!(stack instanceof SlimefunItemStack sfStack)) return false;
            if (!slimefunId.equals(sfStack.getItemId())) return false;
            if (stack.getAmount() != quantity) return false;
            Material material = stack.getType();
            if (material == null || material.isAir()) return false;
            SlimefunItem byItem = SlimefunItem.getByItem(stack);
            if (byItem == null || !slimefunId.equals(byItem.getId())) return false;
            SlimefunItem templateItem = SlimefunItem.getById(slimefunId);
            if (templateItem == null) return false;
            ItemStack template = templateItem.getItem();
            if (!(template instanceof SlimefunItemStack templateSf)
                    || !slimefunId.equals(templateSf.getItemId())) {
                return false;
            }
            SlimefunItem templateByItem = SlimefunItem.getByItem(template);
            if (templateByItem == null || !slimefunId.equals(templateByItem.getId())) return false;
            if (template.getType() != material || template.getAmount() <= 0) return false;
            ItemStack expected = template.clone();
            expected.setAmount(quantity);
            return strictStackEquals(expected, stack);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private static boolean isEmptySlot(ItemStack stack) {
        return stack == null || stack.getType() == null || stack.getType().isAir();
    }

    private static ItemStack[] deepClone(ItemStack[] source) {
        ItemStack[] out = new ItemStack[source.length];
        for (int i = 0; i < source.length; i++) {
            out[i] = source[i] == null ? null : source[i].clone();
        }
        return out;
    }

    private static boolean sameStorage(ItemStack[] a, ItemStack[] b) {
        if (a == b) return true;
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (!strictStackEquals(a[i], b[i])) return false;
        }
        return true;
    }

    /**
     * Strict stack equality: null/air variants are distinct, amount/type must match, and full
     * item meta (including PDC) must be equal. This is deliberately stricter than loose
     * Material/isSimilar comparisons so PDC-bearing items cannot be merged as plain materials.
     */
    static boolean strictStackEquals(ItemStack a, ItemStack b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        Material at = a.getType();
        Material bt = b.getType();
        if (at != bt) return false;
        if (a.getAmount() != b.getAmount()) return false;
        boolean am = a.hasItemMeta();
        boolean bm = b.hasItemMeta();
        if (am != bm) return false;
        if (!am) return true;
        ItemMeta ma = a.getItemMeta();
        ItemMeta mb = b.getItemMeta();
        return ma != null && ma.equals(mb);
    }

    private static final class BukkitGatewayRuntime implements GatewayRuntime {
        private final Player player;
        private final boolean authorized;
        private final Predicate<UUID> identityAllowed;

        BukkitGatewayRuntime(Player player, boolean authorized, Predicate<UUID> identityAllowed) {
            this.player = player;
            this.authorized = authorized;
            this.identityAllowed = identityAllowed;
        }

        @Override public Player player() { return player; }

        @Override public UUID playerId() {
            try { return player.getUniqueId(); } catch (RuntimeException ex) { return null; }
        }

        @Override public boolean mainThread() { return Bukkit.isPrimaryThread(); }

        @Override public boolean online() {
            try { return player.isOnline(); } catch (RuntimeException ex) { return false; }
        }

        @Override public boolean survival() {
            try { return player.getGameMode() == GameMode.SURVIVAL; } catch (RuntimeException ex) { return false; }
        }

        @Override public boolean op() {
            try { return player.isOp(); } catch (RuntimeException ex) { return true; }
        }

        @Override public boolean dead() {
            try { return player.isDead(); } catch (RuntimeException ex) { return true; }
        }

        @Override public boolean isolatedAuthorized() {
            try {
                return authorized && identityAllowed.test(player.getUniqueId());
            } catch (RuntimeException ex) {
                return false;
            }
        }

        @Override public ItemStack[] storageContents() {
            return player.getInventory().getStorageContents();
        }

        @Override public void setStorageContents(ItemStack[] contents) {
            player.getInventory().setStorageContents(contents);
        }

        @Override public void saveData() { player.saveData(); }
    }
}
