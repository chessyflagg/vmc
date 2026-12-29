package io.wasteland.progression.season.slimefun;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Frozen candidate whitelist parsed ONLY from the {@code slimefunCatalog} object of
 * {@code P3-38-REWARD-DRAFT.json} (or an approved frozen copy with the same shape).
 *
 * <p>No label, warning, category or other draft field is used as eligibility evidence.
 * Only the candidate ID and {@code minEra} are frozen. The digest binds Root approval
 * to this exact whitelist snapshot.</p>
 */
public final class SlimefunFrozenRewardCatalog {
    private SlimefunFrozenRewardCatalog() {}

    public static final String ID_PATTERN = "[A-Z0-9_]{1,64}";

    public static boolean validId(String id) {
        return id != null && id.matches(ID_PATTERN);
    }

    public record CatalogEntry(String id, int minEra) {
        public CatalogEntry {
            if (!validId(id)) throw new IllegalArgumentException("invalid slimefun catalog id: " + id);
            if (minEra < 0 || minEra > 3) throw new IllegalArgumentException("invalid minEra: " + minEra);
        }
    }

    public record FrozenCatalog(String sourceVersion, Map<String, CatalogEntry> entries, String digestSha256) {
        public FrozenCatalog {
            sourceVersion = sourceVersion == null ? "" : sourceVersion;
            if (entries == null || entries.isEmpty()) {
                throw new IllegalArgumentException("frozen slimefun catalog must be non-empty");
            }
            TreeMap<String, CatalogEntry> sorted = new TreeMap<>();
            for (Map.Entry<String, CatalogEntry> e : entries.entrySet()) {
                CatalogEntry entry = Objects.requireNonNull(e.getValue(), "catalog entry");
                if (!entry.id().equals(e.getKey())) {
                    throw new IllegalArgumentException("catalog key/id mismatch: " + e.getKey());
                }
                sorted.put(entry.id(), entry);
            }
            entries = Collections.unmodifiableMap(sorted);
            if (digestSha256 == null || !digestSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("invalid catalog digest");
            }
            if (!digestSha256.equals(computeDigest(sorted))) {
                throw new IllegalArgumentException("catalog digest does not match entries");
            }
        }

        public Optional<CatalogEntry> lookup(String id) {
            return Optional.ofNullable(entries.get(id));
        }
    }

    /**
     * Freezes only {@code slimefunCatalog} from the supplied draft JSON snapshot.
     * The caller (later Root wiring) is responsible for persisting the resulting snapshot
     * as part of the frozen settlement/receipt evidence. This method writes nothing.
     */
    public static FrozenCatalog freezeFromDraftJson(String draftJson) {
        if (draftJson == null || draftJson.isBlank()) {
            throw new IllegalArgumentException("draft JSON is missing");
        }
        JsonElement rootEl = JsonParser.parseString(draftJson);
        if (!rootEl.isJsonObject()) throw new IllegalArgumentException("draft root is not an object");
        JsonObject root = rootEl.getAsJsonObject();
        JsonElement catalogEl = root.get("slimefunCatalog");
        if (catalogEl == null || catalogEl.isJsonNull() || !catalogEl.isJsonObject()) {
            throw new IllegalArgumentException("missing slimefunCatalog object");
        }
        TreeMap<String, CatalogEntry> entries = new TreeMap<>();
        for (Map.Entry<String, JsonElement> e : catalogEl.getAsJsonObject().entrySet()) {
            String id = e.getKey();
            if (!validId(id)) throw new IllegalArgumentException("invalid catalog id: " + id);
            if (e.getValue() == null || !e.getValue().isJsonObject()) {
                throw new IllegalArgumentException("catalog entry is not an object: " + id);
            }
            JsonElement minEraEl = e.getValue().getAsJsonObject().get("minEra");
            if (minEraEl == null || minEraEl.isJsonNull() || !minEraEl.isJsonPrimitive()
                    || !minEraEl.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException("catalog minEra missing/non-numeric: " + id);
            }
            int minEra;
            try {
                String raw = minEraEl.getAsString();
                if (!raw.matches("\\d{1,2}")) throw new NumberFormatException("non-integer minEra");
                minEra = Integer.parseInt(raw);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("invalid minEra for " + id, ex);
            }
            entries.put(id, new CatalogEntry(id, minEra));
        }
        if (entries.isEmpty()) throw new IllegalArgumentException("empty slimefunCatalog");
        String sourceVersion = "";
        JsonElement v = root.get("version");
        if (v != null && v.isJsonPrimitive()) sourceVersion = v.getAsString();
        return new FrozenCatalog(sourceVersion, entries, computeDigest(entries));
    }

    public static String computeDigest(SortedMap<String, CatalogEntry> entries) {
        StringBuilder canonical = new StringBuilder();
        for (Map.Entry<String, CatalogEntry> e : entries.entrySet()) {
            canonical.append(e.getKey()).append('=').append(e.getValue().minEra()).append('\n');
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
