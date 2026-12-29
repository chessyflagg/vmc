package io.wasteland.progression.season;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.wasteland.progression.season.LandRewardAllocator.Candidate;
import io.wasteland.progression.season.NativeLandEntitlementPort.Snapshot;
import io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Optional account-ledger extension. Old unpublished CAS records are intentionally unsupported. */
final class LandRewardState {
    static final String VERSION = "p3-land-shared-v2";
    static final String TIE_POLICY = "exact-desc_prior-positive-chapters-desc_uuid-asc";
    record Source(String binding, String digest, Map<UUID, RationalScore> scores, Map<UUID, Integer> prior) {
        Source { scores = Map.copyOf(scores); prior = Map.copyOf(prior); }
    }
    /** Frozen chapter dossier. Missing eligible baselines keep the chapter pending; never drop a candidate. */
    record Request(String season, int chapter, Source source, Map<UUID, Snapshot> baselines) {
        Request { baselines = Map.copyOf(baselines); }
    }
    record Plan(String season, int chapter, String binding, String source, long sequence,
                List<Candidate> candidates, Map<UUID, Integer> units, int unallocated) {
        Plan { candidates = List.copyOf(candidates); units = Map.copyOf(units); }
    }
    private LandRewardState() {}
    static String identity(String season, int chapter) {
        if (season == null || !season.matches("[A-Za-z0-9_-]{1,64}") || chapter < 1 || chapter > 16)
            throw new IllegalArgumentException("invalid chapter identity");
        return season + ":c" + chapter;
    }
    static String planKey(String season, int chapter) { return "land.plan." + identity(season, chapter); }
    static String requestKey(String season, int chapter) { return "land.request." + identity(season, chapter); }
    static String snapshot(Snapshot s) {
        return s.player() + "," + s.configBase() + "," + s.permissionBase() + "," + s.bonus() + "," + s.total();
    }
    static Snapshot snapshot(String raw) {
        String[] f = Objects.requireNonNull(raw).split(",", -1);
        if (f.length != 5) throw new IllegalArgumentException("bad snapshot");
        Snapshot s = new Snapshot(UUID.fromString(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]),
                Integer.parseInt(f[3]), Integer.parseInt(f[4]));
        if (!snapshot(s).equals(raw)) throw new IllegalArgumentException("noncanonical snapshot");
        return s;
    }
    private static String pack(String header, TreeMap<String, String> m) {
        return Base64.getEncoder().encodeToString(CanonicalKV.encode(header, m).getBytes(StandardCharsets.US_ASCII));
    }
    private static TreeMap<String, String> unpack(String header, String raw) {
        try { return CanonicalKV.decode(header, new String(Base64.getDecoder().decode(raw), StandardCharsets.US_ASCII)); }
        catch (DurableCanonicalStore.StoreException ex) { throw new IllegalArgumentException("bad land record", ex); }
    }
    static List<UUID> missing(Request r) {

        return r.source().scores().entrySet().stream()
                .filter(e -> LandRewardAllocator.eligible(e.getValue()) && !r.baselines().containsKey(e.getKey()))
                .map(Map.Entry::getKey).sorted(Comparator.comparing(UUID::toString)).toList();
    }
    static List<UUID> eligibleOrdered(Request r) {

        return r.source().scores().entrySet().stream().filter(e -> LandRewardAllocator.eligible(e.getValue()))
                .map(Map.Entry::getKey).sorted(Comparator.comparing(UUID::toString)).toList();
    }
    static String encode(Request r) {
        TreeMap<String, String> m = new TreeMap<>();
        m.put("season", r.season()); m.put("chapter", "" + r.chapter());
        m.put("binding", r.source().binding()); m.put("source", r.source().digest());
        r.source().scores().forEach((u, s) -> m.put("score." + u,
                s.num() + "/" + s.den() + "," + r.source().prior().getOrDefault(u, 0)));
        r.baselines().forEach((u, s) -> m.put("baseline." + u, snapshot(s)));
        return pack("P3-LAND-REQUEST|3", m);
    }
    static Request decodeRequest(String raw) {
        var m = unpack("P3-LAND-REQUEST|3", raw);
        String season = m.get("season"); int chapter = Integer.parseInt(m.get("chapter"));
        identity(season, chapter); hashes(m.get("binding"), m.get("source"));
        Map<UUID, RationalScore> scores = new HashMap<>(); Map<UUID, Integer> prior = new HashMap<>();
        Map<UUID, Snapshot> baselines = new HashMap<>();
        m.forEach((k, v) -> {
            if (k.startsWith("score.")) {
                UUID u = UUID.fromString(k.substring(6)); String[] f = v.split(",", -1);
                if (f.length != 2 || f[0].length() > 2500) throw new IllegalArgumentException("bad source score");
                RationalScore s = RationalScore.parse(f[0]); int n = Integer.parseInt(f[1]);
                if (s.num().signum() < 0 || s.compareTo(LandRewardAllocator.integer(100)) > 0
                        || n < 0 || n >= chapter) throw new IllegalArgumentException("bad source candidate");
                if (scores.put(u, s) != null) throw new IllegalArgumentException("duplicate source score");
                prior.put(u, n);
            } else if (k.startsWith("baseline.")) {
                UUID u = UUID.fromString(k.substring(9)); Snapshot s = snapshot(v);
                if (!u.equals(s.player())) throw new IllegalArgumentException("wrong baseline owner");
                if (baselines.put(u, s) != null) throw new IllegalArgumentException("duplicate baseline");
            }
        });
        RationalScore sum = LandRewardAllocator.integer(0);
        for (var s : scores.values()) sum = sum.add(s);
        if (!sum.equals(LandRewardAllocator.integer(100))) throw new IllegalArgumentException("source total");
        for (UUID u : baselines.keySet()) if (!scores.containsKey(u)
                || !LandRewardAllocator.eligible(scores.get(u))) throw new IllegalArgumentException("orphan baseline");
        Source source = new Source(m.get("binding"), m.get("source"), scores, prior);
        if (!digest(scores, prior).equals(source.digest())) throw new IllegalArgumentException("source digest");
        Request r = new Request(season, chapter, source, baselines);
        if (!encode(r).equals(raw)) throw new IllegalArgumentException("noncanonical request");
        return r;
    }
    static String encode(Plan p) {
        TreeMap<String, String> m = new TreeMap<>();
        m.put("version", VERSION); m.put("tie", TIE_POLICY); m.put("sequence", "" + p.sequence());
        m.put("season", p.season()); m.put("chapter", "" + p.chapter());
        m.put("binding", p.binding()); m.put("source", p.source()); m.put("unused", "" + p.unallocated());
        for (Candidate c : p.candidates()) m.put("candidate." + c.player(), c.score().num() + "/" + c.score().den()
                + "," + c.priorActiveChapters() + "," + c.nativeTotal() + "," + c.unreflectedUnits());
        p.units().forEach((u, n) -> m.put("units." + u, "" + n));
        return pack("P3-LAND-PLAN|3", m);
    }
    static Plan decodePlan(String raw) {
        var m = unpack("P3-LAND-PLAN|3", raw);
        String season = m.get("season"); int chapter = Integer.parseInt(m.get("chapter"));
        identity(season, chapter); hashes(m.get("binding"), m.get("source"));
        long seq = Long.parseLong(m.get("sequence")); if (seq <= 0) throw new IllegalArgumentException("bad sequence");
        List<Candidate> candidates = new ArrayList<>(); Map<UUID, Integer> units = new HashMap<>();
        m.forEach((k, v) -> {
            if (k.startsWith("candidate.")) {
                String[] f = v.split(",", -1);
                if (f.length != 4 || f[0].length() > 2500) throw new IllegalArgumentException("bad candidate");
                Candidate c = new Candidate(UUID.fromString(k.substring(10)), RationalScore.parse(f[0]),
                        Integer.parseInt(f[1]), Integer.parseInt(f[2]), Long.parseLong(f[3]));
                if (!LandRewardAllocator.eligible(c.score()) || c.priorActiveChapters() >= chapter)
                    throw new IllegalArgumentException("ineligible candidate");
                candidates.add(c);
            } else if (k.startsWith("units.")) {
                if (units.put(UUID.fromString(k.substring(6)), Integer.parseInt(v)) != null)
                    throw new IllegalArgumentException("duplicate unit entry");
            }
        });
        Plan p = new Plan(season, chapter, m.get("binding"), m.get("source"), seq, candidates, units,
                Integer.parseInt(m.get("unused")));
        var expected = LandRewardAllocator.compute((chapter - 1) / 4, candidates);
        if (!expected.units().equals(units) || expected.unallocated() != p.unallocated() || !encode(p).equals(raw))
            throw new IllegalArgumentException("noncanonical allocation");
        return p;
    }
    private static void hashes(String binding, String source) {
        if (binding == null || source == null || !binding.matches("[0-9a-f]{64}") || !source.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("bad binding");
    }
    static List<Plan> plans(Map<String, String> state) {
        return state.entrySet().stream().filter(e -> e.getKey().startsWith("land.plan."))
                .map(e -> decodePlan(e.getValue())).sorted(Comparator.comparingLong(Plan::sequence)).toList();
    }
    static List<Request> requests(Map<String, String> state) {
        return state.entrySet().stream().filter(e -> e.getKey().startsWith("land.request."))
                .map(e -> decodeRequest(e.getValue())).sorted(Comparator.comparing(Request::season)
                        .thenComparingInt(Request::chapter)).toList();
    }
    static Request request(Map<String, String> state, String season, int chapter) {
        String raw = state.get(requestKey(season, chapter));
        return raw == null ? null : decodeRequest(raw);
    }
    static long earned(Map<String, String> state, UUID u) {
        return Long.parseLong(state.getOrDefault("land.earned." + u, "0"));
    }
    static void validate(Map<String, String> state) {
        Set<String> allowed = new HashSet<>();
        Map<String, Request> requestById = new HashMap<>();
        for (Request r : requests(state)) {
            String key = requestKey(r.season(), r.chapter()); allowed.add(key);
            if (!encode(r).equals(state.get(key))) throw new IllegalArgumentException("request key mismatch");
            requestById.put(identity(r.season(), r.chapter()), r);
        }
        Map<String, Plan> plansByKey = new HashMap<>();
        long expectedSequence = 0;
        for (Plan p : plans(state)) {
            String id = identity(p.season(), p.chapter());
            String key = planKey(p.season(), p.chapter()); allowed.add(key);
            if (!encode(p).equals(state.get(key))) throw new IllegalArgumentException("plan key mismatch");
            if (p.sequence() != ++expectedSequence) throw new IllegalArgumentException("land sequence/gap");
            if (plansByKey.put(id, p) != null) throw new IllegalArgumentException("duplicate plan");
        }
        // Every request either has a pending missing baseline (no plan) or a complete frozen plan.
        for (var e : requestById.entrySet()) {
            boolean ready = missing(e.getValue()).isEmpty();
            boolean hasPlan = plansByKey.containsKey(e.getKey());
            if (hasPlan && !ready) throw new IllegalArgumentException("plan with missing baseline");
            if (!hasPlan) for (int c = 1; c < e.getValue().chapter(); c++)
                if (!plansByKey.containsKey(identity(e.getValue().season(), c)))
                    throw new IllegalArgumentException("pending chapter skipped predecessor");
        }
        Map<UUID, Long> running = new HashMap<>();
        Map<String, Integer> lastChapter = new HashMap<>();
        for (Plan p : plans(state)) {
            if (p.chapter() != lastChapter.getOrDefault(p.season(), 0) + 1)
                throw new IllegalArgumentException("land chapter order/gap");
            lastChapter.put(p.season(), p.chapter());
            String id = identity(p.season(), p.chapter());
            Request r = requestById.get(id);
            if (r == null || !p.binding().equals(r.source().binding())
                    || !p.source().equals(r.source().digest())) throw new IllegalArgumentException("plan source mismatch");
            Set<UUID> expected = new HashSet<>(eligibleOrdered(r));
            for (Candidate c : p.candidates()) {
                Snapshot b = r.baselines().get(c.player());
                if (!expected.remove(c.player()) || !c.score().equals(r.source().scores().get(c.player()))
                        || c.priorActiveChapters() != r.source().prior().getOrDefault(c.player(), 0)
                        || c.unreflectedUnits() != running.getOrDefault(c.player(), 0L)
                        || b == null || c.nativeTotal() != b.total())
                    throw new IllegalArgumentException("candidate evidence/cumulative mismatch");
            }
            if (!expected.isEmpty()) throw new IllegalArgumentException("missing candidate");
            p.units().forEach((u, n) -> running.merge(u, (long) n,
                    (x, y) -> Math.addExact(x.longValue(), y.longValue())));
        }
        running.forEach((u, n) -> {
            String key = "land.earned." + u; allowed.add(key);
            if (n <= 0 || n > 25 || !Long.toString(n).equals(state.get(key)))
                throw new IllegalArgumentException("earned double-entry mismatch");
        });
        state.forEach((k, v) -> {
            if (k.startsWith("land.snapshot.")) {
                Snapshot s = snapshot(v);
                if (!k.equals("land.snapshot." + s.player())) throw new IllegalArgumentException("snapshot key mismatch");
                allowed.add(k);
            }
        });
        for (String key : state.keySet()) if (key.startsWith("land.") && !allowed.contains(key))
            throw new IllegalArgumentException("unknown/orphan land field: " + key);
    }
    static void requirePolicy(SeasonModels.FrozenChapterRules rules) {
        if (rules.contentBinding() == null) throw new IllegalStateException("LAND_POLICY_NOT_FROZEN");
        JsonObject root = JsonParser.parseString(rules.rewardPayloadUtf8()).getAsJsonObject();
        JsonObject chapter = root.has("chapter") ? root.getAsJsonObject("chapter") : root;
        JsonObject rewards = chapter.has("rewardDefinition") ? chapter.getAsJsonObject("rewardDefinition") : null;
        if (rewards == null || !rewards.has("landSharedPolicy")
                || !VERSION.equals(rewards.get("landSharedPolicy").getAsString()))
            throw new IllegalStateException("LAND_POLICY_NOT_FROZEN");
        TypedChapterRewardModels.parseFrozenRewardSpec(rules.rewardPayloadUtf8()).ifPresent(spec -> {
            var opts = new ArrayList<>(spec.tier10Choices()); opts.addAll(spec.tier35Choices());
            if (opts.stream().anyMatch(o -> o.rewards().containsKey("EXTRA_LAND_CHUNK")))
                throw new IllegalStateException("LAND_CHOICE_ROUTE_STILL_PRESENT");
        });
        if (rules.effectiveSharedPool().containsKey("EXTRA_LAND_CHUNK")) throw new IllegalStateException("LAND_POOL_ROUTE_STILL_PRESENT");
    }
    private static String digest(Map<UUID, RationalScore> scores, Map<UUID, Integer> prior) {
        TreeMap<String, String> evidence = new TreeMap<>();
        scores.forEach((u, s) -> evidence.put(u.toString(), s.num() + "/" + s.den() + "," + prior.getOrDefault(u, 0)));
        return DurableCanonicalStore.sha256Hex(CanonicalKV.encode("P3-LAND-SOURCE|1", evidence).getBytes(StandardCharsets.US_ASCII));
    }
    static Source source(SeasonLedger ledger, int chapter) {
        synchronized (ledger) {
            if (ledger.fault().isPresent() || !ledger.isChapterCompleted(chapter))
                throw new IllegalStateException("LAND_REQUIRES_HEALTHY_COMPLETED_SETTLEMENT");
            var rules = ledger.frozenRules(chapter).orElseThrow(); requirePolicy(rules);
            Map<UUID, RationalScore> scores = ledger.settledScoresForChapter(chapter);
            RationalScore sum = LandRewardAllocator.integer(0);
            for (var s : scores.values()) {
                if (s.num().signum() < 0 || s.num().bitLength() > 4096 || s.den().bitLength() > 4096)
                    throw new IllegalStateException("invalid settled score");
                sum = sum.add(s);
                if (sum.num().bitLength() > 4096 || sum.den().bitLength() > 4096)
                    throw new IllegalStateException("aggregate settled precision exceeds bound");
            }
            if (!sum.equals(LandRewardAllocator.integer(100))) throw new IllegalStateException("source total");
            Map<UUID, Integer> prior = new HashMap<>();
            for (int c = 1; c < chapter; c++) {
                if (!ledger.isChapterCompleted(c)) throw new IllegalStateException("missing earlier settlement");
                ledger.settledScoresForChapter(c).forEach((u, s) -> { if (s.num().signum() > 0) prior.merge(u, 1, Integer::sum); });
            }
            scores.keySet().forEach(u -> prior.putIfAbsent(u, 0));
            prior.keySet().retainAll(scores.keySet());
            return new Source(rules.effectiveBindingHash(), digest(scores, prior), scores, prior);
        }
    }
}
