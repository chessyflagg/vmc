package io.wasteland.progression.fullseason;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.MalformedJsonException;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Strict JSON reader, typed accessors and deterministic canonical serializer for the
 * generic 16-chapter full-season compiler layer (task 32).
 *
 * Design notes:
 * - Zero Bukkit / ledger / runtime dependency. Pure offline data tooling.
 * - Parsing is fail-closed: malformed JSON, duplicate keys and trailing tokens throw {@link JsonException}.
 * - Unknown-field policy is enforced by {@link FullSeasonLoader} (allow-lists per structural level).
 * - Every parsed value is retained in a generic tree so that the frozen signature can cover ALL semantic
 *   fields (including notes, provenance, disclosure gates, native impl status, ...) without a hand-maintained
 *   field list.
 * - Numbers keep their raw text; canonical form uses {@link BigDecimal#toPlainString()} so that
 *   "72", "72.0" and "7.2E1" are one value while arrays keep their semantic order.
 */
public final class FullSeasonJson {
    private FullSeasonJson() {}

    /** Fail-closed exception for any structural / type / schema violation. */
    public static final class JsonException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public JsonException(String message) { super(message); }
        public JsonException(String message, Throwable cause) { super(message, cause); }
    }

    /** Immutable number wrapper preserving the raw token text. */
    public record Num(String raw) {
        public BigDecimal value() { return new BigDecimal(raw); }
        public boolean isInteger() { return raw.matches("[+-]?\\d+"); }
        public String plain() { return value().toPlainString(); }
    }

    // ---------------------------------------------------------------- parsing

    public static Map<String, Object> readObjectFile(Path path) {
        String json;
        try {
            json = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new JsonException("failed to read JSON file: " + path, ex);
        }
        return parseObject(json, path.toString());
    }

    /** Parses a JSON object document strictly (duplicate keys, trailing tokens, comments and NaN rejected). */
    public static Map<String, Object> parseObject(String json, String label) {
        if (json == null) throw new JsonException(label + ": null JSON text");
        Object parsed = parseWithGsonStrict(json, label);
        if (!(parsed instanceof Map<?, ?> m)) {
            throw new JsonException(label + ": JSON root must be an object");
        }
        return asObject(parsed, "$");
    }

    private static Object parseWithGsonStrict(String json, String label) {
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setStrictness(Strictness.STRICT);
            Object root = readValue(reader, label, "$");
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new JsonException(label + ": trailing content after JSON root");
            }
            return root;
        } catch (MalformedJsonException ex) {
            throw new JsonException(label + ": malformed JSON: " + ex.getMessage(), ex);
        } catch (IOException ex) {
            throw new JsonException(label + ": I/O error reading JSON: " + ex.getMessage(), ex);
        }
    }

    private static Object readValue(JsonReader r, String label, String path) throws IOException {
        JsonToken token = r.peek();
        return switch (token) {
            case BEGIN_OBJECT -> {
                r.beginObject();
                LinkedHashMap<String, Object> map = new LinkedHashMap<>();
                while (r.hasNext()) {
                    String name = r.nextName();
                    if (map.containsKey(name)) {
                        throw new JsonException(label + ": duplicate JSON key at " + path + "." + name);
                    }
                    map.put(name, readValue(r, label, path + "." + name));
                }
                r.endObject();
                yield map;
            }
            case BEGIN_ARRAY -> {
                r.beginArray();
                List<Object> list = new ArrayList<>();
                int idx = 0;
                while (r.hasNext()) {
                    list.add(readValue(r, label, path + "[" + (idx++) + "]"));
                }
                r.endArray();
                yield list;
            }
            case STRING -> r.nextString();
            case NUMBER -> new Num(r.nextString());
            case BOOLEAN -> r.nextBoolean();
            case NULL -> {
                r.nextNull();
                yield null;
            }
            default -> throw new JsonException(label + ": unexpected JSON token " + token + " at " + path);
        };
    }

    /** Deep copies a parsed tree into mutable, independent containers (for tests / mutation tooling). */
    @SuppressWarnings("unchecked")
    public static Object deepCopy(Object value) {
        if (value instanceof Map<?, ?> m) {
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            for (var e : ((Map<String, Object>) m).entrySet()) {
                out.put(e.getKey(), deepCopy(e.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            for (Object o : l) out.add(deepCopy(o));
            return out;
        }
        return value; // String, Num, Boolean, null are immutable
    }

    // ---------------------------------------------------------------- typed accessors

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object v, String path) {
        if (!(v instanceof Map<?, ?> m)) throw new JsonException("expected JSON object at " + path);
        return (Map<String, Object>) m;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asArray(Object v, String path) {
        if (!(v instanceof List<?> l)) throw new JsonException("expected JSON array at " + path);
        return (List<Object>) l;
    }

    public static Map<String, Object> reqObject(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new JsonException("missing required field: " + path + "." + key);
        Object v = obj.get(key);
        if (v == null) throw new JsonException("field must not be null: " + path + "." + key);
        return asObject(v, path + "." + key);
    }

    public static Map<String, Object> optObject(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key) || obj.get(key) == null) return null;
        return asObject(obj.get(key), path + "." + key);
    }

    public static List<Object> reqArray(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new JsonException("missing required field: " + path + "." + key);
        Object v = obj.get(key);
        if (v == null) throw new JsonException("field must not be null: " + path + "." + key);
        return asArray(v, path + "." + key);
    }

    public static String reqString(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new JsonException("missing required field: " + path + "." + key);
        Object v = obj.get(key);
        if (!(v instanceof String s)) throw new JsonException("expected string at " + path + "." + key);
        return s;
    }

    /** Key must exist; may be null or a string. */
    public static String optNullableString(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new JsonException("missing required key (may be null): " + path + "." + key);
        Object v = obj.get(key);
        if (v == null) return null;
        if (!(v instanceof String s)) throw new JsonException("expected string or null at " + path + "." + key);
        return s;
    }

    public static String optString(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key) || obj.get(key) == null) return null;
        return reqString(obj, key, path);
    }

    public static boolean reqBoolean(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new JsonException("missing required field: " + path + "." + key);
        Object v = obj.get(key);
        if (!(v instanceof Boolean b)) throw new JsonException("expected boolean at " + path + "." + key);
        return b;
    }

    public static boolean optBoolean(Map<String, Object> obj, String key, boolean dflt, String path) {
        if (!obj.containsKey(key) || obj.get(key) == null) return dflt;
        return reqBoolean(obj, key, path);
    }

    public static Boolean optNullableBoolean(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new JsonException("missing required key (may be null): " + path + "." + key);
        Object v = obj.get(key);
        if (v == null) return null;
        if (!(v instanceof Boolean b)) throw new JsonException("expected boolean or null at " + path + "." + key);
        return b;
    }

    public static int reqInt(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new JsonException("missing required field: " + path + "." + key);
        return toInt(obj.get(key), path + "." + key);
    }

    public static Integer optNullableInt(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new JsonException("missing required key (may be null): " + path + "." + key);
        Object v = obj.get(key);
        if (v == null) return null;
        return toInt(v, path + "." + key);
    }

    public static int optInt(Map<String, Object> obj, String key, int dflt, String path) {
        if (!obj.containsKey(key) || obj.get(key) == null) return dflt;
        return toInt(obj.get(key), path + "." + key);
    }

    private static int toInt(Object v, String path) {
        if (!(v instanceof Num n) || !n.isInteger()) {
            throw new JsonException("expected exact integer at " + path + ", got " + v);
        }
        try {
            return Integer.parseInt(n.raw());
        } catch (NumberFormatException ex) {
            throw new JsonException("integer out of range at " + path + ": " + n.raw(), ex);
        }
    }

    public static Double optNullableDouble(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new JsonException("missing required key (may be null): " + path + "." + key);
        Object v = obj.get(key);
        if (v == null) return null;
        if (!(v instanceof Num n)) throw new JsonException("expected number or null at " + path + "." + key);
        return n.value().doubleValue();
    }

    public static List<String> reqStringList(Map<String, Object> obj, String key, String path) {
        List<Object> arr = reqArray(obj, key, path);
        List<String> out = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            if (!(arr.get(i) instanceof String s)) {
                throw new JsonException("expected string at " + path + "." + key + "[" + i + "]");
            }
            out.add(s);
        }
        return out;
    }

    public static List<Integer> reqIntList(Map<String, Object> obj, String key, String path) {
        List<Object> arr = reqArray(obj, key, path);
        List<Integer> out = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            out.add(toInt(arr.get(i), path + "." + key + "[" + i + "]"));
        }
        return out;
    }

    public static List<String> optStringList(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key) || obj.get(key) == null) return List.of();
        return reqStringList(obj, key, path);
    }

    public static Map<String, Integer> optIntMap(Map<String, Object> obj, String key, String path) {
        Map<String, Object> mo = optObject(obj, key, path);
        if (mo == null) return Map.of();
        TreeMap<String, Integer> out = new TreeMap<>();
        for (var e : mo.entrySet()) {
            out.put(e.getKey(), toInt(e.getValue(), path + "." + key + "." + e.getKey()));
        }
        return out;
    }

    // ---------------------------------------------------------------- canonical form & hashing

    /**
     * Deterministic canonical JSON: object keys sorted by {@link String#compareTo}, no insignificant
     * whitespace, numbers in plain form, arrays in original (semantic) order, strings escaped uniformly.
     */
    public static String canonicalize(Object value) {
        StringBuilder sb = new StringBuilder(4096);
        writeCanonical(sb, value);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void writeCanonical(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String s) {
            quote(sb, s);
        } else if (v instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (v instanceof Num n) {
            sb.append(n.plain());
        } else if (v instanceof Number n) {
            sb.append(new BigDecimal(n.toString()).toPlainString());
        } else if (v instanceof Map<?, ?> m) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (var e : ((Map<String, Object>) m).entrySet()) sorted.put(e.getKey(), e.getValue());
            sb.append('{');
            boolean first = true;
            for (var e : sorted.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                quote(sb, e.getKey());
                sb.append(':');
                writeCanonical(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof List<?> l) {
            sb.append('[');
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) sb.append(',');
                writeCanonical(sb, l.get(i));
            }
            sb.append(']');
        } else {
            throw new JsonException("cannot canonicalize value of type " + v.getClass().getName());
        }
    }

    public static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        quote(sb, s);
        return sb.toString();
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}
