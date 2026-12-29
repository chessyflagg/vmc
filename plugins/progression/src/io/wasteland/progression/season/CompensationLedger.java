package io.wasteland.progression.season;

import static io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.SeasonModels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/**
 * Deterministic, cross-second byte-identical one-time compensation ledger.
 */
public final class CompensationLedger implements AutoCloseable {
    public static final String HEADER = "P3-COMPENSATION-LEDGER|1";

    public record CompensationEntry(String receiptId, UUID player, Map<String, Integer> items, String breakdown) {}

    private final DurableCanonicalStore store;
    private TreeMap<String, String> state;

    private CompensationLedger(DurableCanonicalStore store, TreeMap<String, String> state) {
        this.store = store;
        this.state = state;
    }

    public static String buildCanonicalBody(String migrationId, String policyVersion,
                                            String sourceCampaignSha, List<CompensationEntry> entries) {
        TreeMap<String, String> kv = new TreeMap<>();
        kv.put("migrationId", migrationId);
        kv.put("policyVersion", policyVersion);
        kv.put("source.campaign.sha256", sourceCampaignSha);
        List<CompensationEntry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(e -> e.player().toString()));
        StringBuilder canon = new StringBuilder();
        for (CompensationEntry e : sorted) {
            String u = e.player().toString();
            String itemsStr = encodeItems(e.items());
            kv.put("entry." + u + ".receiptId", e.receiptId());
            kv.put("entry." + u + ".items", itemsStr);
            kv.put("entry." + u + ".breakdown", e.breakdown());
            kv.put("entry." + u + ".status", ReceiptStatus.AVAILABLE.name());
            canon.append(e.receiptId()).append('|').append(itemsStr).append('|').append(e.breakdown()).append('\n');
        }
        kv.put("entries.sha256", DurableCanonicalStore.sha256Hex(canon.toString().getBytes(StandardCharsets.UTF_8)));
        return CanonicalKV.encode(HEADER, kv);
    }

    public static CompensationLedger openExisting(Path path) throws DurableCanonicalStore.StoreException {
        DurableCanonicalStore s = DurableCanonicalStore.openExisting(path);
        boolean ok = false;
        try {
            TreeMap<String, String> kv = CanonicalKV.decode(HEADER, s.currentBody());
            ok = true;
            return new CompensationLedger(s, kv);
        } finally {
            if (!ok) s.close();
        }
    }

    public synchronized Optional<String> fault() { return store.fault(); }
    public synchronized String migrationId() { return state.get("migrationId"); }
    public synchronized String sourceCampaignSha256() { return state.get("source.campaign.sha256"); }
    public synchronized String entriesSha256() { return state.get("entries.sha256"); }

    public synchronized ReceiptStatus status(UUID player) {
        String v = state.get("entry." + player + ".status");
        return v == null ? ReceiptStatus.EMPTY : ReceiptStatus.valueOf(v);
    }

    public synchronized Map<String, Integer> items(UUID player) {
        return decodeItems(state.get("entry." + player + ".items"));
    }

    public synchronized boolean beginClaim(UUID player) {
        String k = "entry." + player + ".status";
        if (!ReceiptStatus.AVAILABLE.name().equals(state.get(k))) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(k, ReceiptStatus.IN_FLIGHT.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return true;
    }

    public synchronized boolean reconcileInFlight(UUID player, boolean delivered) {
        String k = "entry." + player + ".status";
        if (!ReceiptStatus.IN_FLIGHT.name().equals(state.get(k))) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(k, delivered ? ReceiptStatus.DONE.name() : ReceiptStatus.AVAILABLE.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return true;
    }

    public synchronized List<UUID> listInFlight() {
        List<UUID> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            if (e.getKey().startsWith("entry.") && e.getKey().endsWith(".status")
                    && ReceiptStatus.IN_FLIGHT.name().equals(e.getValue())) {
                String u = e.getKey().substring("entry.".length(), e.getKey().length() - ".status".length());
                out.add(UUID.fromString(u));
            }
        }
        return List.copyOf(out);
    }

    public record PersistedCompensationEntry(
            String receiptId, UUID player, ReceiptStatus status,
            Map<String, Integer> items, String breakdown) {}

    public synchronized Optional<PersistedCompensationEntry> entry(UUID player) {
        Objects.requireNonNull(player, "player");
        String prefix = "entry." + player + ".";
        String receiptId = state.get(prefix + "receiptId");
        String statusRaw = state.get(prefix + "status");
        if (receiptId == null || statusRaw == null) return Optional.empty();
        return Optional.of(new PersistedCompensationEntry(
                receiptId,
                player,
                ReceiptStatus.valueOf(statusRaw),
                decodeItems(state.get(prefix + "items")),
                state.getOrDefault(prefix + "breakdown", "")));
    }

    /** Read-only snapshot of all persisted compensation entries. */
    public synchronized List<PersistedCompensationEntry> allEntries() {
        List<PersistedCompensationEntry> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            String k = e.getKey();
            if (k.startsWith("entry.") && k.endsWith(".status")) {
                String u = k.substring("entry.".length(), k.length() - ".status".length());
                entry(UUID.fromString(u)).ifPresent(out::add);
            }
        }
        return List.copyOf(out);
    }

    @Override public void close() { store.close(); }
}
