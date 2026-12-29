package io.wasteland.progression.season;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Deterministic, timestamp-free canonical ASCII KV codec with round-trip verification.
 */
public final class CanonicalKV {
    private CanonicalKV() {}

    public static String encode(String header, Map<String, String> map) {
        Objects.requireNonNull(header, "header");
        if (!header.matches("[A-Za-z0-9_|.-]{3,64}")) {
            throw new IllegalArgumentException("invalid header");
        }
        TreeMap<String, String> sorted = new TreeMap<>(map);
        StringBuilder sb = new StringBuilder(512);
        sb.append(header).append('\n');
        sb.append("entries|").append(sorted.size()).append('\n');
        for (var e : sorted.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || v == null || !isSafeField(k) || !isSafeField(v)) {
                throw new IllegalArgumentException("unsafe key/value in canonical KV: " + k);
            }
            sb.append("K|").append(k).append('|').append(v).append('\n');
        }
        return sb.toString();
    }

    public static TreeMap<String, String> decode(String expectedHeader, String body) throws DurableCanonicalStore.StoreException {
        try {
            String[] rawLines = body.split("\n", -1);
            if (rawLines.length < 3 || !rawLines[rawLines.length - 1].isEmpty()) {
                throw new IllegalArgumentException("missing trailing newline");
            }
            if (!expectedHeader.equals(rawLines[0])) {
                throw new IllegalArgumentException("header mismatch: expected " + expectedHeader + " got " + rawLines[0]);
            }
            String[] countLine = rawLines[1].split("\\|", -1);
            if (countLine.length != 2 || !"entries".equals(countLine[0])) {
                throw new IllegalArgumentException("malformed entries count");
            }
            int expectedCount = Integer.parseInt(countLine[1]);
            if (expectedCount != rawLines.length - 3) {
                throw new IllegalArgumentException("entry count mismatch");
            }
            TreeMap<String, String> out = new TreeMap<>();
            for (int i = 2; i < rawLines.length - 1; i++) {
                String[] f = rawLines[i].split("\\|", -1);
                if (f.length != 3 || !"K".equals(f[0])) {
                    throw new IllegalArgumentException("malformed KV line " + i);
                }
                if (out.putIfAbsent(f[1], f[2]) != null) {
                    throw new IllegalArgumentException("duplicate key: " + f[1]);
                }
            }
            if (!encode(expectedHeader, out).equals(body)) {
                throw new IllegalArgumentException("non-canonical key ordering or formatting");
            }
            return out;
        } catch (RuntimeException ex) {
            throw new DurableCanonicalStore.StoreException(
                    DurableCanonicalStore.Reason.CORRUPT, "invalid canonical KV: " + ex.getMessage(), ex);
        }
    }

    private static boolean isSafeField(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E || c == '|') return false;
        }
        return true;
    }
}
