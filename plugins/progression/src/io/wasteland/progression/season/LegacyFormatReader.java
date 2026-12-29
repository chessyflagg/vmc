package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Pure read-only parser for real P2 ledger formats (ZERO writes to legacy files):
 * 1. P2 campaign.tsv + campaign-v3.properties (schema=3)
 * 2. P2 p2a-rewards.ledger (P2A-RECEIPT-LEDGER|1 + trailing SHA-256)
 * 3. P2 regions-v1.properties (schema=1)
 * Rejects unknown schemas, corrupt checksums, malformed rows, or contribution sum mismatches (fail-closed).
 */
public final class LegacyFormatReader {
    private LegacyFormatReader() {}

    public static final class LegacyFormatException extends IOException {
        public LegacyFormatException(String message) { super(message); }
        public LegacyFormatException(String message, Throwable cause) { super(message, cause); }
    }

    // ---- P2 CampaignPlan (matches CampaignPlan.java format) ----

    public record LegacyGoal(int chapter, String key, String title, String kind, String arg, int target) {
        public boolean isUnambiguousMaterialRefund() {
            return Set.of("donate", "sf", "medicine").contains(kind);
        }
        public boolean isAmbiguousAirdrop() {
            return "airdrop".equals(kind);
        }
    }

    public record LegacyChapter(int id, int era, String title, List<Integer> prerequisites, List<LegacyGoal> goals) {}

    public record LegacyCampaignPlan(List<LegacyChapter> chapters, Map<String, LegacyGoal> goalsByKey, String fingerprint) {}

    public record LegacyCampaignSnapshot(
            String sha256,
            String fingerprint,
            int era,
            String transition,
            boolean paused,
            boolean hasPendingDonation,
            String pendingDonationTx,
            Set<Integer> completedChapters,
            Set<Integer> incompleteChapters,
            Map<String, Integer> countsByGoal,
            Map<String, Map<UUID, Integer>> contribByGoal,
            Map<String, Map<UUID, ReceiptStatus>> receiptsById,
            List<String> inFlightReceipts,
            Map<String, Integer> incompleteAirdropCounts) {}

    // ---- P2A Receipt Ledger (matches P2AReceiptLedger.java P2A-RECEIPT-LEDGER|1) ----

    public record LegacyP2aPlayerReceipt(
            int chapter, UUID player, ReceiptStatus status,
            String tier, String lockedChoice,
            Map<String, Integer> baseMaterials, Map<String, Integer> delivery,
            Map<String, Map<String, Integer>> choiceOptions,
            Map<String, String> choiceNames) {
        public LegacyP2aPlayerReceipt(
                int chapter, UUID player, ReceiptStatus status,
                String tier, String lockedChoice,
                Map<String, Integer> baseMaterials, Map<String, Integer> delivery) {
            this(chapter, player, status, tier, lockedChoice, baseMaterials, delivery, Map.of(), Map.of());
        }
        public LegacyP2aPlayerReceipt(
                int chapter, UUID player, ReceiptStatus status,
                String tier, String lockedChoice,
                Map<String, Integer> baseMaterials, Map<String, Integer> delivery,
                Map<String, Map<String, Integer>> choiceOptions) {
            this(chapter, player, status, tier, lockedChoice, baseMaterials, delivery, choiceOptions, Map.of());
        }
    }

    public record LegacyP2aSnapshot(
            boolean present,
            String sha256,
            Set<Integer> settledChapters,
            List<LegacyP2aPlayerReceipt> receipts,
            List<LegacyP2aPlayerReceipt> inFlightReceipts) {
        public static LegacyP2aSnapshot absent() {
            return new LegacyP2aSnapshot(false, "ABSENT", Set.of(), List.of(), List.of());
        }
    }

    // ---- P2 Region Ledger (matches RegionLedger.java schema=1) ----

    public record LegacyRegionSnapshot(
            boolean present,
            String sha256,
            boolean globalPaused,
            Map<String, String> regionStates,
            List<String> activeTransitions,
            List<String> pendingDonations,
            List<String> inFlightRecords) {
        public static LegacyRegionSnapshot absent() {
            return new LegacyRegionSnapshot(false, "ABSENT", false, Map.of(), List.of(), List.of(), List.of());
        }
    }

    // =========================================================================
    // 1. Read P2 campaign.tsv
    // =========================================================================

    public static LegacyCampaignPlan readCampaignPlan(Path campaignTsv) throws LegacyFormatException {
        try {
            String raw = Files.readString(campaignTsv, StandardCharsets.UTF_8);
            record Draft(int id, int era, String title, List<Integer> pre, List<LegacyGoal> goals) {}
            Map<Integer, Draft> drafts = new LinkedHashMap<>();
            Map<String, LegacyGoal> goalMap = new LinkedHashMap<>();
            for (String row : raw.split("\\R")) {
                if (row.isBlank() || row.startsWith("#")) continue;
                String[] a = row.split("\\|", -1);
                if ("C".equals(a[0]) && a.length == 5) {
                    int id = Integer.parseInt(a[1]);
                    int era = Integer.parseInt(a[2]) - 1;
                    if (id != drafts.size() + 1 || era < 0 || era > 3) {
                        throw new LegacyFormatException("invalid chapter order/era: " + row);
                    }
                    List<Integer> pre = a[4].isBlank() ? List.of()
                            : Arrays.stream(a[4].split(",")).map(Integer::parseInt).toList();
                    drafts.put(id, new Draft(id, era, a[3], pre, new ArrayList<>()));
                } else if ("G".equals(a[0]) && a.length == 7) {
                    int ch = Integer.parseInt(a[1]);
                    int target = Integer.parseInt(a[6]);
                    if (!drafts.containsKey(ch) || !a[2].matches("[a-z0-9_]{1,48}") || target < 1 || target > 100_000
                            || !Set.of("donate", "sf", "medicine", "place", "sfplace", "harvest", "kill", "visit", "airdrop", "voyage").contains(a[4])) {
                        throw new LegacyFormatException("invalid goal row: " + row);
                    }
                    LegacyGoal g = new LegacyGoal(ch, a[2], a[3], a[4], a[5], target);
                    if (goalMap.putIfAbsent(g.key(), g) != null) {
                        throw new LegacyFormatException("duplicate goal key: " + g.key());
                    }
                    drafts.get(ch).goals().add(g);
                } else {
                    throw new LegacyFormatException("unknown campaign.tsv row: " + row);
                }
            }
            List<LegacyChapter> chapters = drafts.values().stream()
                    .map(d -> new LegacyChapter(d.id(), d.era(), d.title(), List.copyOf(d.pre()), List.copyOf(d.goals())))
                    .toList();
            if (chapters.isEmpty() || chapters.stream().anyMatch(c -> c.goals().isEmpty())) {
                throw new LegacyFormatException("incomplete campaign.tsv plan");
            }
            // Match CampaignPlan.java record toString fingerprint formula
            String canonicalChapters = toCampaignPlanChaptersString(chapters);
            String fp = UUID.nameUUIDFromBytes(canonicalChapters.getBytes(StandardCharsets.UTF_8)).toString();
            return new LegacyCampaignPlan(List.copyOf(chapters), Collections.unmodifiableMap(goalMap), fp);
        } catch (LegacyFormatException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new LegacyFormatException("failed to parse campaign.tsv: " + ex.getMessage(), ex);
        }
    }

    /** Exact structural string matching CampaignPlan.Chapter & CampaignPlan.Goal record toString(). */
    private static String toCampaignPlanChaptersString(List<LegacyChapter> chapters) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < chapters.size(); i++) {
            if (i > 0) sb.append(", ");
            LegacyChapter c = chapters.get(i);
            sb.append("Chapter[id=").append(c.id()).append(", era=").append(c.era())
                    .append(", title=").append(c.title()).append(", prerequisites=").append(c.prerequisites())
                    .append(", goals=[");
            for (int j = 0; j < c.goals().size(); j++) {
                if (j > 0) sb.append(", ");
                LegacyGoal g = c.goals().get(j);
                sb.append("Goal[chapter=").append(g.chapter()).append(", key=").append(g.key())
                        .append(", title=").append(g.title()).append(", kind=").append(g.kind())
                        .append(", arg=").append(g.arg()).append(", target=").append(g.target()).append(']');
            }
            sb.append("]]");
        }
        return sb.append(']').toString();
    }

    // =========================================================================
    // 2. Read P2 campaign-v3.properties (schema=3)
    // =========================================================================

    public static LegacyCampaignSnapshot readCampaignLedger(Path campaignProps, LegacyCampaignPlan plan) throws LegacyFormatException {
        try {
            if (!Files.isRegularFile(campaignProps)) {
                throw new LegacyFormatException("missing legacy campaign file: " + campaignProps);
            }
            String sha = DurableCanonicalStore.sha256File(campaignProps);
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(campaignProps)) {
                p.load(in);
            }
            if (!"3".equals(p.getProperty("schema"))) {
                throw new LegacyFormatException("unsupported campaign schema: " + p.getProperty("schema"));
            }
            String fp = p.getProperty("fingerprint");
            if (fp == null || !fp.equals(plan.fingerprint())) {
                throw new LegacyFormatException("campaign fingerprint mismatch (expected " + plan.fingerprint() + ", got " + fp + ")");
            }
            int era = Integer.parseInt(requireProp(p, "era"));
            if (era < 0 || era > 4) throw new LegacyFormatException("era out of range: " + era);
            String transition = requireProp(p, "transition");
            if (!Set.of("NONE", "REQUESTED", "APPLYING").contains(transition)) {
                throw new LegacyFormatException("unknown transition: " + transition);
            }
            String pausedRaw = requireProp(p, "paused");
            if (!Set.of("true", "false").contains(pausedRaw)) {
                throw new LegacyFormatException("invalid paused flag: " + pausedRaw);
            }
            boolean paused = Boolean.parseBoolean(pausedRaw);

            String pendingTx = p.getProperty("donation.tx");
            boolean hasPending = pendingTx != null;

            Map<String, Map<UUID, Integer>> contribByGoal = new LinkedHashMap<>();
            Map<String, Integer> sumsByGoal = new HashMap<>();
            Map<String, Map<UUID, ReceiptStatus>> receiptsById = new TreeMap<>();
            List<String> inFlightReceipts = new ArrayList<>();

            for (String k : p.stringPropertyNames()) {
                if (k.startsWith("contrib.")) {
                    int split = k.indexOf('.', 8);
                    if (split < 0) throw new LegacyFormatException("malformed contrib key: " + k);
                    String goalKey = k.substring(8, split);
                    if (!plan.goalsByKey().containsKey(goalKey)) {
                        throw new LegacyFormatException("unknown contrib goal: " + goalKey);
                    }
                    UUID u = UUID.fromString(k.substring(split + 1));
                    int q = Integer.parseInt(p.getProperty(k));
                    if (q < 1) throw new LegacyFormatException("non-positive contrib: " + k);
                    contribByGoal.computeIfAbsent(goalKey, x -> new TreeMap<>(Comparator.comparing(UUID::toString))).put(u, q);
                    sumsByGoal.merge(goalKey, q, Math::addExact);
                } else if (k.startsWith("receipt.")) {
                    int split = k.indexOf('.', 8);
                    if (split < 0) throw new LegacyFormatException("malformed receipt key: " + k);
                    String rId = k.substring(8, split);
                    UUID u = UUID.fromString(k.substring(split + 1));
                    ReceiptStatus st = ReceiptStatus.valueOf(p.getProperty(k));
                    if (!Set.of(ReceiptStatus.AVAILABLE, ReceiptStatus.IN_FLIGHT, ReceiptStatus.DONE).contains(st)) {
                        throw new LegacyFormatException("invalid legacy receipt status: " + k);
                    }
                    receiptsById.computeIfAbsent(rId, x -> new TreeMap<>(Comparator.comparing(UUID::toString))).put(u, st);
                    if (st == ReceiptStatus.IN_FLIGHT) inFlightReceipts.add(rId + ":" + u);
                }
            }

            Map<String, Integer> countsByGoal = new LinkedHashMap<>();
            for (LegacyGoal g : plan.goalsByKey().values()) {
                int cnt = Integer.parseInt(p.getProperty("count." + g.key(), "0"));
                if (cnt < 0 || cnt > g.target()) {
                    throw new LegacyFormatException("goal count out of bounds: " + g.key() + "=" + cnt);
                }
                if (cnt != sumsByGoal.getOrDefault(g.key(), 0)) {
                    throw new LegacyFormatException("contribution sum mismatch for " + g.key());
                }
                countsByGoal.put(g.key(), cnt);
            }

            Set<Integer> completed = new TreeSet<>();
            Set<Integer> incomplete = new TreeSet<>();
            Map<String, Integer> incompleteAirdrops = new TreeMap<>();
            for (LegacyChapter ch : plan.chapters()) {
                boolean done = ch.goals().stream().allMatch(g -> countsByGoal.getOrDefault(g.key(), 0) == g.target());
                if (done) {
                    completed.add(ch.id());
                } else {
                    incomplete.add(ch.id());
                    for (LegacyGoal g : ch.goals()) {
                        int c = countsByGoal.getOrDefault(g.key(), 0);
                        if (g.isAmbiguousAirdrop() && c > 0) {
                            incompleteAirdrops.put(g.key(), c);
                        }
                    }
                }
            }
            Collections.sort(inFlightReceipts);

            return new LegacyCampaignSnapshot(
                    sha, fp, era, transition, paused, hasPending, pendingTx,
                    Collections.unmodifiableSet(completed), Collections.unmodifiableSet(incomplete),
                    Collections.unmodifiableMap(countsByGoal), Collections.unmodifiableMap(contribByGoal),
                    Collections.unmodifiableMap(receiptsById), List.copyOf(inFlightReceipts),
                    Collections.unmodifiableMap(incompleteAirdrops));
        } catch (LegacyFormatException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new LegacyFormatException("failed to parse campaign-v3.properties: " + ex.getMessage(), ex);
        }
    }

    // =========================================================================
    // 3. Read P2 p2a-rewards.ledger (real P2A-RECEIPT-LEDGER|1 format)
    // =========================================================================

    public static LegacyP2aSnapshot readP2aReceiptLedger(Path p2aFile) throws LegacyFormatException {
        if (p2aFile == null || !Files.exists(p2aFile)) {
            return LegacyP2aSnapshot.absent();
        }
        try {
            byte[] raw = Files.readAllBytes(p2aFile);
            String sha = DurableCanonicalStore.sha256Hex(raw);
            // Verify strict ASCII + trailing SHA256|<64-hex>\n identical to P2AReceiptLedger
            String body = DurableCanonicalStore.verifyAndExtractBody(raw);
            String[] lines = body.split("\n", -1);
            if (lines.length < 3 || !lines[lines.length - 1].isEmpty()) {
                throw new LegacyFormatException("p2a ledger missing trailing newline");
            }
            int idx = 0;
            if (!"P2A-RECEIPT-LEDGER|1".equals(lines[idx++])) {
                throw new LegacyFormatException("unsupported p2a ledger header: " + lines[0]);
            }
            String[] chHeader = splitExact(lines[idx++], "chapters", 2);
            int chapterCount = Integer.parseInt(chHeader[1]);
            if (chapterCount < 0 || chapterCount > 16) {
                throw new LegacyFormatException("p2a chapter count out of range: " + chapterCount);
            }

            Set<Integer> settledChapters = new TreeSet<>();
            List<LegacyP2aPlayerReceipt> receipts = new ArrayList<>();
            List<LegacyP2aPlayerReceipt> inFlight = new ArrayList<>();
            int lastChapter = 0;

            for (int cIdx = 0; cIdx < chapterCount; cIdx++) {
                String[] c = splitExact(lines[idx++], "C", 8);
                int ch = Integer.parseInt(c[1]);
                if (ch <= lastChapter || ch > 16) throw new LegacyFormatException("p2a chapters not ascending");
                lastChapter = ch;
                settledChapters.add(ch);
                int poolCount = Integer.parseInt(c[6]);
                int playerCount = Integer.parseInt(c[7]);
                for (int t = 0; t < poolCount; t++) {
                    splitExact(lines[idx++], "T", 3);
                }
                Set<UUID> seenPlayersInChapter = new HashSet<>();
                for (int pIdx = 0; pIdx < playerCount; pIdx++) {
                    String[] f = splitExact(lines[idx++], "P", 12);
                    UUID player = UUID.fromString(f[1]);
                    if (!seenPlayersInChapter.add(player)) {
                        throw new LegacyFormatException("duplicate p2a player row in chapter " + ch + ": " + player);
                    }
                    String tier = f[5];
                    if (!Set.of("NONE", "STANDARD", "MAJOR").contains(tier)) {
                        throw new LegacyFormatException("unknown p2a tier: " + tier);
                    }
                    Map<String, Map<String, Integer>> choiceOpts = new LinkedHashMap<>();
                    Map<String, String> choiceNames = new LinkedHashMap<>();
                    if (!"NONE".equals(tier)) {
                        for (int o = 0; o < 3; o++) {
                            String[] of = splitExact(lines[idx++], "O", 5);
                            if (!tier.equals(of[1])) {
                                throw new LegacyFormatException("p2a option tier mismatch: expected " + tier + " got " + of[1]);
                            }
                            String decodedName = decodeUtf8Base64(of[3]);
                            Map<String, Integer> optItems = SeasonModels.decodeItems(of[4]);
                            if (choiceOpts.putIfAbsent(of[2], optItems) != null) {
                                throw new LegacyFormatException("duplicate p2a option choice: " + of[2]);
                            }
                            choiceNames.put(of[2], decodedName);
                        }
                    }
                    Map<String, Integer> materials = SeasonModels.decodeItems(f[8]);
                    ReceiptStatus st = ReceiptStatus.valueOf(f[9]);
                    String lockedChoice = "-".equals(f[10]) ? null : f[10];
                    Map<String, Integer> delivery = SeasonModels.decodeItems(f[11]);
                    if (st == ReceiptStatus.EMPTY && (lockedChoice != null || !delivery.isEmpty())) {
                        throw new LegacyFormatException("EMPTY p2a receipt cannot have lockedChoice or delivery in chapter " + ch);
                    }
                    var r = new LegacyP2aPlayerReceipt(
                            ch, player, st, tier, lockedChoice, materials, delivery,
                            Collections.unmodifiableMap(choiceOpts),
                            Collections.unmodifiableMap(choiceNames));
                    receipts.add(r);
                    if (st == ReceiptStatus.IN_FLIGHT) inFlight.add(r);
                }
            }
            if (idx != lines.length - 1) {
                throw new LegacyFormatException("unexpected trailing lines in p2a ledger");
            }
            return new LegacyP2aSnapshot(true, sha, Collections.unmodifiableSet(settledChapters),
                    List.copyOf(receipts), List.copyOf(inFlight));
        } catch (LegacyFormatException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new LegacyFormatException("failed to parse p2a-rewards.ledger: " + ex.getMessage(), ex);
        }
    }

    // =========================================================================
    // 4. Read P2 regions-v1.properties (schema=1)
    // =========================================================================

    public static LegacyRegionSnapshot readRegionLedger(Path regionProps) throws LegacyFormatException {
        if (regionProps == null || !Files.exists(regionProps)) {
            return LegacyRegionSnapshot.absent();
        }
        try {
            String sha = DurableCanonicalStore.sha256File(regionProps);
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(regionProps)) {
                p.load(in);
            }
            if (!"1".equals(p.getProperty("schema"))) {
                throw new LegacyFormatException("unsupported region ledger schema: " + p.getProperty("schema"));
            }
            boolean globalPaused = Boolean.parseBoolean(p.getProperty("global.paused", "false"));
            Map<String, String> regionStates = new TreeMap<>();
            List<String> activeTransitions = new ArrayList<>();
            List<String> pendingDonations = new ArrayList<>();
            List<String> inFlight = new ArrayList<>();

            for (String k : p.stringPropertyNames()) {
                if (!k.startsWith("region.")) continue;
                String v = p.getProperty(k, "");
                if (k.endsWith(".state")) {
                    String rid = k.substring("region.".length(), k.length() - ".state".length());
                    if (!Set.of("UNDISCOVERED", "INVESTIGATING", "REPAIRING", "RESTORED").contains(v)) {
                        throw new LegacyFormatException("unknown region state: " + k + "=" + v);
                    }
                    regionStates.put(rid, v);
                } else if (k.endsWith(".transition") && !"NONE".equals(v)) {
                    activeTransitions.add(k + "=" + v);
                } else if (k.endsWith(".tx.id")) {
                    pendingDonations.add(k + "=" + v);
                } else if ((k.contains(".receipt.") || k.contains(".ration.")) && "IN_FLIGHT".equals(v)) {
                    inFlight.add(k);
                }
            }
            Collections.sort(activeTransitions);
            Collections.sort(pendingDonations);
            Collections.sort(inFlight);
            return new LegacyRegionSnapshot(true, sha, globalPaused, Collections.unmodifiableMap(regionStates),
                    List.copyOf(activeTransitions), List.copyOf(pendingDonations), List.copyOf(inFlight));
        } catch (LegacyFormatException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new LegacyFormatException("failed to parse regions-v1.properties: " + ex.getMessage(), ex);
        }
    }

    private static String requireProp(Properties p, String k) throws LegacyFormatException {
        String v = p.getProperty(k);
        if (v == null) throw new LegacyFormatException("missing property: " + k);
        return v;
    }

    private static String[] splitExact(String line, String tag, int count) throws LegacyFormatException {
        String[] f = line.split("\\|", -1);
        if (f.length != count || !tag.equals(f[0])) {
            throw new LegacyFormatException("expected " + tag + " with " + count + " fields, got: " + line);
        }
        return f;
    }

    private static String decodeUtf8Base64(String b64) throws CharacterCodingException {
        byte[] raw = Base64.getDecoder().decode(b64);
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString();
    }
}
