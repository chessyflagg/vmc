package io.wasteland.progression;

import io.wasteland.progression.season.CanonicalKV;
import io.wasteland.progression.season.DurableCanonicalStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Durable one-time receipt + workshop ledger for personal industrial milestones.
 * Reuses the existing {@link DurableCanonicalStore} (OS file lock, SHA-256 framing, atomic move,
 * sticky fault) and {@link CanonicalKV} codecs. Values are printable ASCII without '|'.
 * Isolated file ({@code p4-industry-milestones.ledger}); never touches chapter/state/season ledgers.
 */
final class P4IndustryLedger implements AutoCloseable {
    static final String HEADER = "P4-INDUSTRY-MILESTONES|1";
    static final String STATUS_AVAILABLE = "AVAILABLE";
    static final String STATUS_IN_FLIGHT = "IN_FLIGHT";
    static final String STATUS_DONE = "DONE";

    private final DurableCanonicalStore store;
    private TreeMap<String, String> state;

    private P4IndustryLedger(DurableCanonicalStore store, TreeMap<String, String> state) {
        this.store = store;
        this.state = state;
    }

    static P4IndustryLedger open(Path file) throws IOException {
        if (Files.exists(file)) {
            DurableCanonicalStore store = DurableCanonicalStore.openExisting(file);
            boolean ok = false;
            try {
                TreeMap<String, String> state = CanonicalKV.decode(HEADER, store.currentBody());
                ok = true;
                return new P4IndustryLedger(store, state);
            } finally {
                if (!ok) store.close();
            }
        }
        String initial = CanonicalKV.encode(HEADER, new TreeMap<>());
        DurableCanonicalStore store = DurableCanonicalStore.createNew(file, initial);
        boolean ok = false;
        try {
            TreeMap<String, String> state = CanonicalKV.decode(HEADER, store.currentBody());
            ok = true;
            return new P4IndustryLedger(store, state);
        } finally {
            if (!ok) store.close();
        }
    }

    synchronized Optional<String> fault() { return store.fault(); }

    synchronized String get(String key) { return state.get(key); }

    synchronized List<String> keysWithPrefix(String prefix) {
        List<String> out = new ArrayList<>();
        for (String key : state.keySet()) if (key.startsWith(prefix)) out.add(key);
        return List.copyOf(out);
    }

    synchronized void put(String key, String value) {
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(key, value);
        persist(next);
    }

    synchronized void putAll(Map<String, String> updates) {
        TreeMap<String, String> next = new TreeMap<>(state);
        next.putAll(updates);
        persist(next);
    }

    synchronized void remove(String key) {
        if (!state.containsKey(key)) return;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.remove(key);
        persist(next);
    }

    private void persist(TreeMap<String, String> next) {
        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
    }

    @Override public synchronized void close() { store.close(); }
}
