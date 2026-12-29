package io.wasteland.progression.season;

import static io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.SeasonModels.*;
import java.nio.file.Path;
import java.util.*;

/**
 * Independent claim overlay for legacy CampaignLedger & P2AReceiptLedger unclaimed rewards.
 * Security invariants:
 * - Legacy archive files remain 100% byte-immutable (zero writes).
 * - Bound to (migrationId, seasonId, legacy.campaign.sha256, legacy.p2a.sha256) at creation.
 * - NO createOrOpen(): commit creates once via createNew(); resume/bootstrap MUST use openExisting()
 *   so a deleted or missing overlay NEVER silently recreates empty (preventing double legacy claims).
 */
public final class LegacyClaimOverlay implements AutoCloseable {
    public static final String HEADER = "P3-LEGACY-OVERLAY|1";
    private final DurableCanonicalStore store;
    private TreeMap<String, String> state;

    private LegacyClaimOverlay(DurableCanonicalStore store, TreeMap<String, String> state) {
        this.store = store;
        this.state = state;
    }

    /** First-time creation ONLY (during uncommitted migration commit). Refuses if file already exists. */
    public static LegacyClaimOverlay createNew(Path path, String migrationId, String seasonId,
                                               String legacyCampaignSha256, String legacyP2aSha256)
            throws DurableCanonicalStore.StoreException {
        Objects.requireNonNull(migrationId, "migrationId");
        Objects.requireNonNull(seasonId, "seasonId");
        Objects.requireNonNull(legacyCampaignSha256, "legacyCampaignSha256");
        Objects.requireNonNull(legacyP2aSha256, "legacyP2aSha256");
        TreeMap<String, String> fresh = new TreeMap<>();
        fresh.put("schema", "1");
        fresh.put("migrationId", migrationId);
        fresh.put("seasonId", seasonId);
        fresh.put("legacy.campaign.sha256", legacyCampaignSha256);
        fresh.put("legacy.p2a.sha256", legacyP2aSha256);
        DurableCanonicalStore s = DurableCanonicalStore.createNew(path, CanonicalKV.encode(HEADER, fresh));
        return new LegacyClaimOverlay(s, fresh);
    }

    /** Strict open of an existing overlay with full identity binding check. Missing file fails closed. */
    public static LegacyClaimOverlay openExisting(Path path, String expectedMigrationId, String expectedSeasonId,
                                                  String expectedCampaignSha256, String expectedP2aSha256)
            throws DurableCanonicalStore.StoreException {
        DurableCanonicalStore s = DurableCanonicalStore.openExisting(path);
        boolean ok = false;
        try {
            TreeMap<String, String> kv = CanonicalKV.decode(HEADER, s.currentBody());
            if (!"1".equals(kv.get("schema"))) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "unsupported overlay schema");
            }
            if (!Objects.equals(expectedMigrationId, kv.get("migrationId"))
                    || !Objects.equals(expectedSeasonId, kv.get("seasonId"))
                    || !Objects.equals(expectedCampaignSha256, kv.get("legacy.campaign.sha256"))
                    || !Objects.equals(expectedP2aSha256, kv.get("legacy.p2a.sha256"))) {
                throw new DurableCanonicalStore.StoreException(
                        DurableCanonicalStore.Reason.CORRUPT, "overlay identity/hash binding mismatch");
            }
            // Validate all persisted overlay status/delivery entries on reopen (fail-closed on corruption)
            for (var e : kv.entrySet()) {
                String k = e.getKey();
                if (!k.startsWith("ov.")) continue;
                if (k.endsWith(".status")) {
                    ReceiptStatus st = ReceiptStatus.valueOf(e.getValue());
                    if (!Set.of(ReceiptStatus.AVAILABLE, ReceiptStatus.IN_FLIGHT, ReceiptStatus.DONE).contains(st)) {
                        throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "invalid overlay status: " + k);
                    }
                    String base = k.substring(0, k.length() - ".status".length());
                    if (!kv.containsKey(base + ".delivery")) {
                        throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "overlay status missing locked delivery: " + base);
                    }
                } else if (k.endsWith(".delivery")) {
                    try {
                        decodeItems(e.getValue());
                    } catch (RuntimeException ex) {
                        throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "corrupt overlay delivery: " + k, ex);
                    }
                }
            }
            ok = true;
            return new LegacyClaimOverlay(s, kv);
        } finally {
            if (!ok) s.close();
        }
    }

    public synchronized void setFaultHook(DurableCanonicalStore.FaultHook hook) { store.setFaultHook(hook); }
    public synchronized Optional<String> fault() { return store.fault(); }

    private static String statusKey(RewardSourceKind kind, String legacyReceiptId, UUID player) {
        return "ov." + kind.name() + "." + legacyReceiptId + "." + player + ".status";
    }

    private static String deliveryKey(RewardSourceKind kind, String legacyReceiptId, UUID player) {
        return "ov." + kind.name() + "." + legacyReceiptId + "." + player + ".delivery";
    }

    private static String choiceKey(RewardSourceKind kind, String legacyReceiptId, UUID player) {
        return "ov." + kind.name() + "." + legacyReceiptId + "." + player + ".choice";
    }

    public synchronized Optional<String> lockedChoice(RewardSourceKind kind, String legacyReceiptId, UUID player) {
        String v = state.get(choiceKey(kind, legacyReceiptId, player));
        return (v == null || v.isEmpty() || "-".equals(v)) ? Optional.empty() : Optional.of(v);
    }

    public synchronized Optional<Map<String, Integer>> lockedDelivery(RewardSourceKind kind, String legacyReceiptId, UUID player) {
        String v = state.get(deliveryKey(kind, legacyReceiptId, player));
        if (v == null) return Optional.empty();
        return Optional.of(decodeItems(v));
    }

    public synchronized ReceiptStatus effectiveStatus(RewardSourceKind kind, String legacyReceiptId, UUID player, ReceiptStatus original) {
        if (original == ReceiptStatus.DONE || original == ReceiptStatus.EMPTY) return original;
        String v = state.get(statusKey(kind, legacyReceiptId, player));
        return v == null ? original : ReceiptStatus.valueOf(v);
    }

    public synchronized boolean beginClaim(RewardSourceKind kind, String legacyReceiptId, UUID player,
                                           ReceiptStatus original, Map<String, Integer> delivery) {
        return beginClaim(kind, legacyReceiptId, player, original, null, delivery);
    }

    /**
     * Durable reservation for legacy claim overlay.
     * Once a choice & delivery are locked on first beginClaim, they are IMMUTABLE even if
     * reconciled back to AVAILABLE (matching original P2A native semantics). Any attempt to
     * overwrite with a different choice or delivery is refused.
     */
    public synchronized boolean beginClaim(RewardSourceKind kind, String legacyReceiptId, UUID player,
                                           ReceiptStatus original, String choiceId, Map<String, Integer> delivery) {
        if (effectiveStatus(kind, legacyReceiptId, player, original) != ReceiptStatus.AVAILABLE) return false;
        if (delivery == null || delivery.isEmpty()) return false;
        String encodedDelivery = encodeItems(delivery);
        String encodedChoice = (choiceId == null || choiceId.isBlank()) ? "-" : choiceId.trim();
        if (!"-".equals(encodedChoice) && !encodedChoice.matches("[A-Za-z0-9_-]{1,48}")) {
            throw new IllegalArgumentException("invalid overlay choiceId: " + encodedChoice);
        }

        String dk = deliveryKey(kind, legacyReceiptId, player);
        String ck = choiceKey(kind, legacyReceiptId, player);
        String existingDelivery = state.get(dk);
        String existingChoice = state.get(ck);
        if (existingDelivery != null) {
            // Choice and delivery are IMMUTABLE once locked!
            if (!existingDelivery.equals(encodedDelivery)) return false;
            String normExistingChoice = (existingChoice == null || existingChoice.isEmpty()) ? "-" : existingChoice;
            if (!normExistingChoice.equals(encodedChoice)) return false;
        }

        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(statusKey(kind, legacyReceiptId, player), ReceiptStatus.IN_FLIGHT.name());
        if (existingDelivery == null) {
            next.put(dk, encodedDelivery);
            next.put(ck, encodedChoice);
        }
        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return true;
    }

    public synchronized boolean reconcileInFlight(RewardSourceKind kind, String legacyReceiptId, UUID player, boolean delivered) {
        String sk = statusKey(kind, legacyReceiptId, player);
        if (!ReceiptStatus.IN_FLIGHT.name().equals(state.get(sk))) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(sk, delivered ? ReceiptStatus.DONE.name() : ReceiptStatus.AVAILABLE.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return true;
    }

    public synchronized List<String> listInFlight() {
        List<String> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            if (e.getKey().endsWith(".status") && ReceiptStatus.IN_FLIGHT.name().equals(e.getValue())) {
                out.add(e.getKey().substring(0, e.getKey().length() - ".status".length()));
            }
        }
        return List.copyOf(out);
    }

    @Override public void close() { store.close(); }
}
