package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import com.deleted.xapocalypse.xApocalypseUtils;
import io.wasteland.progression.era2.Era2C7Evidence.MedicalUse;
import io.wasteland.progression.era2.Era2C7Models;
import io.wasteland.progression.later.LaterChapterEngine;
import io.wasteland.progression.later.LaterChapterEngine.LaterResult;
import io.wasteland.progression.later.LaterChapterEngine.MedicalReservation;
import io.wasteland.progression.later.LaterOpenGate.OpenProof;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * One narrow world-interaction listener for the shared C9-C16 runtime. It owns only:
 * <ul>
 *   <li>real direct node interaction events (block right-click / entity right-click); the actual node
 *       id/position/physical marker identity and player natural-walk/no-teleport checks happen in the
 *       shared runtime against explicit config and the live main thread world;</li>
 *   <li>the C12/C14 medicine use two-phase before/after observation and the C7-verified natural
 *       infection provenance state machine ({@link SeasonC7NaturalInfectionGuard.Policy}) - it reuses
 *       the existing {@link LaterChapterEngine} consumption transactions, never a second ledger or a
 *       second base implementation. This bridge is active only while a C12/C14 hybrid goal is open and
 *       the later medical lane is enabled; the C7 bridge/guard are closed once C7 is completed.</li>
 * </ul>
 * It never handles teleport/move/join/quit/world-change/vehicle-exit: those remain Root central hooks
 * (no duplicate central listener). It never grants progress directly.
 */
final class LaterNativeWorldBridge implements Listener, AutoCloseable {
    interface Host {
        boolean nodeInteractionActive();
        void handleNodeBlock(Player player, Block block);
        void handleNodeEntity(Player player, Entity entity);

        boolean medicalActive();
        LaterChapterEngine medicalEngine();
        String medicalGoalId();
        OpenProof medicalProof();
        boolean medicalActorEligible(Player player);
        void notifyMedicalResult(Player player, LaterResult result);
    }

    private static final int MAX_PENDING_USES = 32;
    private static final long PENDING_TTL_MS = 1_000L;

    private final JavaPlugin plugin;
    private final Host host;
    private final String world;
    private final xApocalypse xa;
    private final NamespacedKey medicineKey;
    private final SeasonC7NaturalInfectionGuard.Policy infectionPolicy;
    private final SeasonC7MedicalBridge.EventIdentityTokens eventTokens = new SeasonC7MedicalBridge.EventIdentityTokens();
    private final LinkedHashMap<UUID, PendingUse> pendingUses = new LinkedHashMap<>(MAX_PENDING_USES, 0.75f, true);
    private volatile boolean closed;

    private static final class PendingUse {
        final UUID player;
        final String txId;
        final MedicalUse before;
        final int heldSlot;
        final Object eventIdentity;
        boolean nestedInterference;

        PendingUse(UUID player, String txId, MedicalUse before, int heldSlot, Object eventIdentity) {
            this.player = player;
            this.txId = txId;
            this.before = before;
            this.heldSlot = heldSlot;
            this.eventIdentity = eventIdentity;
        }
    }

    private record Hit(Zombie zombie, Player player, UUID zombieId, UUID playerId, String worldName) {}

    LaterNativeWorldBridge(JavaPlugin plugin, Host host, String world) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.host = Objects.requireNonNull(host, "host");
        this.world = Objects.requireNonNull(world, "world");
        this.medicineKey = Objects.requireNonNull(NamespacedKey.fromString("xapocalypse:medicine"), "xapocalypse:medicine");
        var xaPlugin = plugin.getServer().getPluginManager().getPlugin("xApocalypse");
        this.xa = (xaPlugin instanceof xApocalypse x && x.isEnabled()) ? x : null;
        this.infectionPolicy = new SeasonC7NaturalInfectionGuard.Policy(world);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    // ------------------------------------------------------------------ node direct interactions

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onNodeBlock(PlayerInteractEvent event) {
        if (closed || event == null || !Bukkit.isPrimaryThread() || !host.nodeInteractionActive()) return;
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (event.getHand() != null && event.getHand() != EquipmentSlot.HAND) return;
        Block block = event.getClickedBlock();
        Player player = event.getPlayer();
        if (block == null || player == null) return;
        host.handleNodeBlock(player, block);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onNodeEntity(PlayerInteractEntityEvent event) {
        if (closed || event == null || !Bukkit.isPrimaryThread() || !host.nodeInteractionActive()) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        Player player = event.getPlayer();
        Entity entity = event.getRightClicked();
        if (player == null || entity == null || entity instanceof Player) return;
        host.handleNodeEntity(player, entity);
    }

    // ------------------------------------------------------------------ medicine use two-phase observation

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onMedicineUseBefore(PlayerInteractEvent event) {
        if (closed || event == null || !host.medicalActive()) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) return;
        captureBefore(event.getPlayer(), event.getItem(), event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onMedicineUseAfter(PlayerInteractEvent event) {
        if (closed || event == null || !host.medicalActive()) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) return;
        resolveAfter(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onMedicineConsumeBefore(PlayerItemConsumeEvent event) {
        if (closed || event == null || !host.medicalActive()) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        captureBefore(event.getPlayer(), event.getItem(), event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onMedicineConsumeAfter(PlayerItemConsumeEvent event) {
        if (closed || event == null || !host.medicalActive()) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        resolveAfter(event.getPlayer(), event);
    }

    private void captureBefore(Player player, ItemStack eventItem, Object eventIdentity) {
        if (closed || player == null || eventItem == null || eventIdentity == null) return;
        if (!host.medicalActorEligible(player)) return;
        PendingUse existing = pendingUses.get(player.getUniqueId());
        if (existing != null) {
            if (existing.eventIdentity != eventIdentity) existing.nestedInterference = true;
            return;
        }
        String medicineId = medicineIdOf(eventItem);
        if (medicineId == null || !Era2C7Models.MEDICINE_IDS.contains(medicineId)) return;
        int heldSlot = player.getInventory().getHeldItemSlot();
        ItemStack inSlot = player.getInventory().getItem(heldSlot);
        if (inSlot == null || inSlot.getType() != eventItem.getType()
                || !medicineId.equals(medicineIdOf(inSlot))) return;
        String rawEventId = eventTokens.claimToken(eventIdentity);
        if (rawEventId == null) return;
        LaterChapterEngine eng = host.medicalEngine();
        String goalId = host.medicalGoalId();
        if (eng == null || goalId == null) return;
        MedicalUse before = snapshotBefore(player, heldSlot, medicineId);
        if (before == null) return;
        MedicalReservation reservation = eng.beginMedicalUse(player.getUniqueId(), goalId, rawEventId,
                before, player.getWorld() == null ? "" : player.getWorld().getName(), host.medicalProof());
        if (reservation == null || !reservation.reserved()) {
            releaseIfInfected(player, before);
            host.notifyMedicalResult(player, reservation == null ? null : reservation.denial());
            return;
        }
        if (pendingUses.size() >= MAX_PENDING_USES) {
            Iterator<java.util.Map.Entry<UUID, PendingUse>> it = pendingUses.entrySet().iterator();
            if (it.hasNext()) {
                PendingUse stale = it.next().getValue();
                it.remove();
                if (stale != null) {
                    LaterResult keep = eng.completeMedicalUse(stale.txId, null, host.medicalProof());
                    plugin.getLogger().severe("[P3-Later] evicted unobserved medicine tx left PENDING ("
                            + (keep == null ? "NO_RESULT" : keep.code()) + ") for console reconciliation");
                }
            }
        }
        pendingUses.put(player.getUniqueId(),
                new PendingUse(player.getUniqueId(), reservation.txId(), before, heldSlot, eventIdentity));
    }

    private void resolveAfter(Player player, Object eventIdentity) {
        if (closed || player == null || eventIdentity == null) return;
        PendingUse use = pendingUses.get(player.getUniqueId());
        if (use == null || use.eventIdentity != eventIdentity) return;
        pendingUses.remove(player.getUniqueId());
        if (!host.medicalActive()) return; // durable tx remains pending for reconciliation
        LaterChapterEngine eng = host.medicalEngine();
        if (eng == null) return;
        MedicalUse after;
        if (use.nestedInterference || player.getInventory().getHeldItemSlot() != use.heldSlot) {
            after = null;
        } else {
            after = snapshotAfter(player, use.heldSlot, use.before.medicineId());
        }
        LaterResult res = eng.completeMedicalUse(use.txId, after, host.medicalProof());
        if (res != null && res.credited()) {
            infectionPolicy.confirmTreatment(player.getUniqueId(), use.before.remainingSeconds());
            host.notifyMedicalResult(player, res);
        } else if (res != null && "NO_EFFECTIVE_USE".equals(res.code())) {
            if (after != null && after.handAmount() >= use.before.handAmount()) {
                if (use.before.infectionObservable() && use.before.infected() && !use.before.selfHarmOrForcedInfection()) {
                    infectionPolicy.releaseUnconfirmedTreatment(player.getUniqueId(), use.before.remainingSeconds());
                }
            }
            if (after != null && after.handAmount() < use.before.handAmount()) host.notifyMedicalResult(player, res);
        } else if (res != null && (LaterChapterEngine.CODE_MEDICAL_UNOBSERVABLE_PENDING.equals(res.code())
                || LaterChapterEngine.CODE_MEDICAL_DIFF_UNCERTAIN_PENDING.equals(res.code()))) {
            plugin.getLogger().severe("[P3-Later] medicine tx left PENDING (" + res.code()
                    + ") for console reconciliation");
            host.notifyMedicalResult(player, res);
        } else {
            host.notifyMedicalResult(player, res);
        }
    }

    private void releaseIfInfected(Player player, MedicalUse before) {
        if (player == null || before == null) return;
        if (before.infectionObservable() && before.infected() && !before.selfHarmOrForcedInfection()) {
            infectionPolicy.releaseUnconfirmedTreatment(player.getUniqueId(), before.remainingSeconds());
        }
    }

    // ------------------------------------------------------------------ C7-verified natural infection provenance

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onZombieDamagedBefore(EntityDamageByEntityEvent event) {
        if (closed || !Bukkit.isPrimaryThread() || event == null) return;
        long now = System.currentTimeMillis();
        if (!medicalActiveOnMainThread()) {
            infectionPolicy.clearAll();
            return;
        }
        infectionPolicy.prune(now);
        Hit hit = hitShape(event);
        if (hit == null || !actorEligible(hit.player) || !isTrustedZombie(hit.zombie)) return;
        Boolean before = liveInfected(hit.playerId);
        if (before == null || before) return;
        infectionPolicy.clearPlayer(hit.playerId);
        infectionPolicy.rememberBefore(event, hit.zombieId, hit.playerId, hit.worldName, now);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onZombieDamagedAfter(EntityDamageByEntityEvent event) {
        if (closed || !Bukkit.isPrimaryThread() || event == null) return;
        long now = System.currentTimeMillis();
        if (!medicalActiveOnMainThread()) {
            infectionPolicy.clearAll();
            return;
        }
        Hit hit = hitShape(event);
        if (hit == null) {
            infectionPolicy.discardPending(event);
            return;
        }
        SeasonC7NaturalInfectionGuard.Policy.Pending pending = infectionPolicy.takeAfter(event,
                hit.zombieId, hit.playerId, hit.worldName, event.isCancelled(), event.getFinalDamage(), now);
        if (pending == null) return;
        if (!actorEligible(hit.player) || !isTrustedZombie(hit.zombie)) return;
        Long remaining = liveRemainingIfInfected(hit.playerId);
        if (remaining == null || remaining <= 0L) return;
        infectionPolicy.recordEpisode(hit.playerId, hit.zombieId, hit.worldName, remaining, now);
    }

    private boolean medicalActiveOnMainThread() {
        try {
            return host.medicalActive();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private Hit hitShape(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Zombie zombie)) return null;
        if (!(event.getEntity() instanceof Player player)) return null;
        UUID zombieId = zombie.getUniqueId();
        UUID playerId = player.getUniqueId();
        if (zombieId == null || playerId == null) return null;
        try {
            World zw = zombie.getWorld();
            World pw = player.getWorld();
            if (zw == null || pw == null || zw != pw || !world.equals(zw.getName())) return null;
            return new Hit(zombie, player, zombieId, playerId, zw.getName());
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private boolean actorEligible(Player player) {
        if (player == null) return false;
        try {
            return host.medicalActorEligible(player) && player.isOnline() && !player.isDead()
                    && player.getGameMode() == GameMode.SURVIVAL && !player.isOp()
                    && player.getWorld() != null && world.equals(player.getWorld().getName());
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean isTrustedZombie(Zombie zombie) {
        if (zombie == null) return false;
        try {
            if (xa == null || !xa.isEnabled() || xa.getUtils() == null) return false;
            if (!zombie.isValid() || zombie.isDead()) return false;
            if (DefenseEvent.owned(zombie)) return false;
            if (zombie.getPersistentDataContainer().has(xApocalypseUtils.TURNED_ZOMBIE_KEY, PersistentDataType.BYTE)) {
                return false;
            }
            return xa.getUtils().isManagedZombie(zombie);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ live xApocalypse reads / snapshots

    private Boolean liveInfected(UUID playerId) {
        try {
            if (playerId == null || xa == null || !xa.isEnabled()) return null;
            var im = xa.getInfectionManager();
            return im == null ? null : im.isInfected(playerId);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private Long liveRemainingSeconds(UUID playerId) {
        try {
            if (playerId == null || xa == null || !xa.isEnabled()) return null;
            var im = xa.getInfectionManager();
            return im == null ? null : im.getRemainingSeconds(playerId);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private Long liveRemainingIfInfected(UUID playerId) {
        try {
            if (playerId == null || xa == null || !xa.isEnabled()) return null;
            var im = xa.getInfectionManager();
            if (im == null || !im.isInfected(playerId)) return null;
            return im.getRemainingSeconds(playerId);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private String medicineIdOf(ItemStack stack) {
        if (stack == null || stack.getType().name().equals("AIR") || !stack.hasItemMeta()) return null;
        try {
            String id = stack.getItemMeta().getPersistentDataContainer().get(medicineKey, PersistentDataType.STRING);
            return (id == null || id.isBlank()) ? null : id.trim();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private Integer medicineCountInSlot(Player player, int heldSlot, String medicineId) {
        ItemStack slot = player.getInventory().getItem(heldSlot);
        if (slot == null || slot.getType().name().equals("AIR")) return 0;
        String id = medicineIdOf(slot);
        if (id != null) return medicineId.equals(id) ? Math.max(0, slot.getAmount()) : null;
        if ("GLASS_BOTTLE".equals(slot.getType().name()) && "z_antidote".equals(medicineId)) return 0;
        return null;
    }

    private MedicalUse snapshotBefore(Player player, int heldSlot, String medicineId) {
        Integer amount = medicineCountInSlot(player, heldSlot, medicineId);
        if (amount == null) return null;
        if (xa == null || !xa.isEnabled()) return MedicalUse.unobservable(medicineId, amount);
        try {
            var im = xa.getInfectionManager();
            if (im == null) return MedicalUse.unobservable(medicineId, amount);
            boolean infected = im.isInfected(player.getUniqueId());
            long remaining = Math.max(0L, im.getRemainingSeconds(player.getUniqueId()));
            boolean legitimate = !infected || legitimateTreatment(player, medicineId, true, remaining);
            return new MedicalUse(medicineId, amount, infected, remaining, true, infected && !legitimate);
        } catch (RuntimeException | LinkageError ex) {
            return MedicalUse.unobservable(medicineId, amount);
        }
    }

    private MedicalUse snapshotAfter(Player player, int heldSlot, String medicineId) {
        Integer amount = medicineCountInSlot(player, heldSlot, medicineId);
        if (amount == null) return null;
        if (xa == null || !xa.isEnabled()) return MedicalUse.unobservable(medicineId, amount);
        try {
            var im = xa.getInfectionManager();
            if (im == null) return MedicalUse.unobservable(medicineId, amount);
            boolean infected = im.isInfected(player.getUniqueId());
            long remaining = Math.max(0L, im.getRemainingSeconds(player.getUniqueId()));
            return new MedicalUse(medicineId, amount, infected, remaining, true, false);
        } catch (RuntimeException | LinkageError ex) {
            return MedicalUse.unobservable(medicineId, amount);
        }
    }

    private boolean legitimateTreatment(Player player, String medicineId, boolean infectedBefore,
                                        long remainingSecondsBefore) {
        if (closed || !Bukkit.isPrimaryThread() || player == null) return false;
        long now = System.currentTimeMillis();
        if (!medicalActiveOnMainThread()) {
            infectionPolicy.clearAll();
            return false;
        }
        infectionPolicy.prune(now);
        if (!actorEligible(player)) return false;
        if (!infectedBefore || remainingSecondsBefore <= 0L) return false;
        UUID playerId = player.getUniqueId();
        Boolean stillInfected = liveInfected(playerId);
        if (stillInfected == null) return false;
        if (!stillInfected) {
            infectionPolicy.clearPlayer(playerId);
            return false;
        }
        Long actualRemaining = liveRemainingSeconds(playerId);
        if (actualRemaining == null) return false;
        return infectionPolicy.authorizeTreatment(playerId, infectedBefore, remainingSecondsBefore,
                true, actualRemaining, now);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        pendingUses.clear();
        eventTokens.clear();
        infectionPolicy.clearAll();
        try {
            HandlerList.unregisterAll(this);
        } catch (RuntimeException ignored) {
        }
    }
}
