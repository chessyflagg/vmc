package io.wasteland.progression;

import io.wasteland.progression.era2.Era2C7Engine;
import io.wasteland.progression.era2.Era2C7Engine.C7Result;
import io.wasteland.progression.era2.Era2C7Engine.MedicalUseReservation;
import io.wasteland.progression.era2.Era2C7Evidence.MedicalUse;
import io.wasteland.progression.era2.Era2C7Models;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Dedicated, narrowly scoped C7 medicine-use bridge.
 *
 * <p>This listener is NOT registered on plugin startup and NEVER while C3 is open. The owning
 * {@link SeasonC7RuntimeSupport} creates it only when all of the following are true:
 * C3 is completed and closed, C6 is completed, C7 is genuinely open, the C7 joint rescue/clear goal is
 * open, the C3 medical-native operator was enabled and the xApocalypse infection manager is live. It is
 * closed as soon as that goal stops being open or the support closes. Therefore the existing C3 listeners
 * (which are always registered by {@code NativeEra1C1Service}) are no-ops for C3 once C3 is completed, and
 * there is exactly one C7 medical owner at any time.
 *
 * <p>The two-phase contract is the same proven native event shape used by C3:
 * LOWEST (ignoreCancelled=false) captures the immutable BEFORE snapshot of the SAME event object and
 * durably reserves through the existing C7 engine/ledger; MONITOR (ignoreCancelled=false) of that SAME
 * event object re-reads the SAME hotbar slot and resolves from the real before/after differential.
 * Event cancellation is never an input. The bridge never grants progress, never writes the ledger
 * directly and never logs per event; only a bounded pending map and an identity-keyed weak token map are
 * kept in memory.
 */
final class SeasonC7MedicalBridge implements Listener, AutoCloseable {
    private static final int MAX_PENDING_USES = 32;

    private final JavaPlugin plugin;
    private final SeasonC7RuntimeSupport support;
    private final EventIdentityTokens eventTokens = new EventIdentityTokens();
    private final LinkedHashMap<UUID, PendingUse> pendingUses =
            new LinkedHashMap<>(MAX_PENDING_USES, 0.75f, true);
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

    SeasonC7MedicalBridge(JavaPlugin plugin, SeasonC7RuntimeSupport support) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.support = Objects.requireNonNull(support, "support");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onMedicineUseBefore(PlayerInteractEvent event) {
        if (closed || support == null || event == null || !support.acceptsC7MedicalEvents()) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) return;
        captureBefore(event.getPlayer(), event.getItem(), event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onMedicineUseAfter(PlayerInteractEvent event) {
        if (closed || support == null || event == null || !support.acceptsC7MedicalEvents()) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) return;
        resolveAfter(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onMedicineConsumeBefore(PlayerItemConsumeEvent event) {
        if (closed || support == null || event == null || !support.acceptsC7MedicalEvents()) return;
        if (event.getHand() != EquipmentSlot.HAND) return; // off-hand consumption never counts
        captureBefore(event.getPlayer(), event.getItem(), event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onMedicineConsumeAfter(PlayerItemConsumeEvent event) {
        if (closed || support == null || event == null || !support.acceptsC7MedicalEvents()) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        resolveAfter(event.getPlayer(), event);
    }

    private void captureBefore(Player player, ItemStack eventItem, Object eventIdentity) {
        if (closed || player == null || eventItem == null || eventIdentity == null) return;
        if (!support.isMedicalActorEligible(player)) return;
        PendingUse existing = pendingUses.get(player.getUniqueId());
        if (existing != null) {
            if (existing.eventIdentity != eventIdentity) existing.nestedInterference = true;
            return; // nested/replayed before events never borrow the outer tx
        }
        String medicineId = support.medicineIdOf(eventItem);
        if (medicineId == null || !Era2C7Models.MEDICINE_IDS.contains(medicineId)) return;
        int heldSlot = player.getInventory().getHeldItemSlot();
        ItemStack inSlot = player.getInventory().getItem(heldSlot);
        if (inSlot == null || inSlot.getType() != eventItem.getType()
                || !medicineId.equals(support.medicineIdOf(inSlot))) {
            return; // event item must be the real main-hand medicine
        }
        String rawEventId = eventTokens.claimToken(eventIdentity);
        if (rawEventId == null) return; // same native event object cannot reserve twice
        Era2C7Engine eng = support.engineOrNull();
        if (eng == null) return;
        MedicalUse before = support.snapshotMedicalUseBefore(player, heldSlot, medicineId);
        if (before == null) return;
        MedicalUseReservation reservation = eng.beginMedicalUse(
                player.getUniqueId(), rawEventId, before, player.getWorld().getName(),
                System.currentTimeMillis(), support.nativeProofForMedical());
        if (!reservation.reserved()) {
            support.releaseNaturalTreatment(player,before);
            support.sendMedicalDenial(player, reservation.denial());
            return;
        }
        if (pendingUses.size() >= MAX_PENDING_USES) {
            Iterator<Map.Entry<UUID, PendingUse>> it = pendingUses.entrySet().iterator();
            if (it.hasNext()) {
                PendingUse stale = it.next().getValue();
                it.remove();
                if (stale != null) {
                    // Cannot observe this use any more: keep the durable tx PENDING for console reconciliation.
                    C7Result keep = eng.completeMedicalUse(stale.txId, null, support.nativeProofForMedical());
                    plugin.getLogger().severe("[P3-Era2-C7] evicted unobserved medicine tx left PENDING ("
                            + (keep == null ? "NO_RESULT" : keep.code()) + ") for console reconciliation");
                }
            }
        }
        pendingUses.put(player.getUniqueId(),
                new PendingUse(player.getUniqueId(), reservation.txId(), before, heldSlot, eventIdentity));
    }

    /** MONITOR of the SAME event object that reserved the tx: resolve from the real differential only. */
    private void resolveAfter(Player player, Object eventIdentity) {
        if (closed || player == null || eventIdentity == null) return;
        PendingUse use = pendingUses.get(player.getUniqueId());
        if (use == null || use.eventIdentity != eventIdentity) return;
        pendingUses.remove(player.getUniqueId());
        if (!support.acceptsC7MedicalEvents()) return; // durable tx remains pending for reconciliation
        Era2C7Engine eng = support.engineOrNull();
        if (eng == null) return;
        MedicalUse after;
        if (use.nestedInterference || player.getInventory().getHeldItemSlot() != use.heldSlot) {
            after = null; // hotbar switched between LOWEST and MONITOR: hand identity lost -> uncertain
        } else {
            after = support.snapshotMedicalUseAfter(player, use.heldSlot, use.before.medicineId());
        }
        C7Result res = eng.completeMedicalUse(use.txId, after, support.nativeProofForMedical());
        if (res.credited()) {
            support.confirmNaturalTreatment(player,use.before);
            support.notifyC7Progress(player, res);
        } else if ("NO_EFFECTIVE_USE".equals(res.code())) {
            if(after!=null&&after.handAmount()>=use.before.handAmount())support.releaseNaturalTreatment(player,use.before);
            if (after != null && after.handAmount() < use.before.handAmount()) {
                support.sendMedicalMessage(player, res.message());
            }
        } else if (Era2C7Engine.CODE_MEDICAL_UNOBSERVABLE_PENDING.equals(res.code())
                || Era2C7Engine.CODE_MEDICAL_DIFF_UNCERTAIN_PENDING.equals(res.code())) {
            plugin.getLogger().severe("[P3-Era2-C7] medicine tx left PENDING (" + res.code()
                    + ") for console reconciliation");
            support.sendMedicalMessage(player, support.playerFacingMessage(res));
        } else {
            support.sendMedicalMessage(player, support.playerFacingMessage(res));
        }
    }

    boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        pendingUses.clear();
        eventTokens.clear();
        HandlerList.unregisterAll(this);
    }

    /**
     * Identity-keyed weak token map (no strong retention of native event objects). A re-fired event for the
     * same object is dropped; two distinct objects are never merged even if they happen to be equals().
     */
    static final class EventIdentityTokens {
        private final Map<IdentityWeakKey, String> tokens = new HashMap<>();

        synchronized String claimToken(Object event) {
            if (event == null) return null;
            prune();
            IdentityWeakKey probe = new IdentityWeakKey(event);
            if (tokens.containsKey(probe)) return null;
            String token = "med-" + UUID.randomUUID();
            tokens.put(new IdentityWeakKey(event), token);
            return token;
        }

        synchronized int size() {
            prune();
            return tokens.size();
        }

        synchronized void clear() {
            tokens.clear();
        }

        private void prune() {
            Iterator<Map.Entry<IdentityWeakKey, String>> it = tokens.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getKey().get() == null) it.remove();
            }
        }

        private static final class IdentityWeakKey extends WeakReference<Object> {
            private final int hash;

            IdentityWeakKey(Object referent) {
                super(referent);
                this.hash = System.identityHashCode(referent);
            }

            @Override
            public int hashCode() {
                return hash;
            }

            @Override
            public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof IdentityWeakKey key)) return false;
                Object mine = get();
                return mine != null && mine == key.get();
            }
        }
    }
}
