package io.wasteland.progression;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Immutable, strictly validated P2-A plan: 16 chapters, 85 goals, weights, shared resource pools and
 * one-time theme choices. Pure Java, no Bukkit, no ledger, no I/O except reading the given streams.
 *
 * <p>Material names are only format-checked ({@code [A-Z0-9_]+}) unless the caller supplies a
 * {@code validateMaterial} predicate (e.g. a real Paper {@code Material} lookup). Without a predicate
 * this class does NOT claim that any material exists in Minecraft/Paper.
 *
 * <p>{@code estimated_cost_min} is only validated as a bounded positive integer; it is an unmeasured
 * planning estimate and never used by allocation.
 */
public final class P2APlan {

    public static final int CHAPTER_COUNT = 16;
    public static final int GOAL_COUNT = 85;
    public static final int WEIGHT_TOTAL = 100;
    public static final int MAX_TARGET = 100_000;
    public static final int MAX_COST_MIN = 100_000;
    public static final int MAX_POOL_QUANTITY = 100_000;
    public static final int MAX_ITEM_QUANTITY = 10_000;
    public static final int MAX_POOL_MATERIALS = 64;
    public static final int MAX_OPTION_ITEMS = 8;
    public static final int MAX_TEXT_LENGTH = 128;
    public static final int MAX_NAME_LENGTH = 64;
    public static final int MAX_ERA = 4;
    public static final int MAX_INPUT_BYTES = 1 << 20;

    /** Fallback item: granted in addition to (not taken from) the pools. */
    public static final String FALLBACK_MATERIAL = "BREAD";
    public static final int FALLBACK_QUANTITY = 1;
    public static final int FALLBACK_MAX_PLAYERS = 100;

    public static final String RULES_VERSION = "p2a-rules-v1";
    public static final List<String> CHOICE_IDS = List.of("engineering", "equipment", "memorial");
    public static final List<ChoiceTier> CHOICE_TIERS = List.of(ChoiceTier.STANDARD, ChoiceTier.MAJOR);

    public static final String VALIDATION_FORMAT_ONLY = "FORMAT_ONLY";
    public static final String VALIDATION_CALLER_PREDICATE = "CALLER_PREDICATE";

    private static final String CAMPAIGN = "campaign";
    private static final String WEIGHTS = "weights";
    private static final String POOLS = "pools";
    private static final String CHOICES = "choices";

    private static final String CAMPAIGN_HEADER_PREFIX = "# C|chapter|era|title|prerequisites";
    private static final String WEIGHTS_HEADER = "goal_id\tchapter\tkind\ttarget\tweight_pct\testimated_cost_min";
    private static final String POOLS_HEADER = "chapter\tmaterial\tquantity";
    private static final String CHOICES_HEADER = "chapter\ttier\tchoice\tname\titems";

    private static final Pattern POS_INT = Pattern.compile("[1-9][0-9]{0,9}");
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final Pattern KIND = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    private static final Pattern ARGUMENT = Pattern.compile("[A-Za-z0-9_,-]{1,200}");
    private static final Pattern MATERIAL = Pattern.compile("[A-Z0-9_]{1,64}");

    // ------------------------------------------------------------------ data model

    /** Material + quantity. Used for pool entries and for choice-option items. */
    public record ItemAmount(String material, int quantity) {
        public ItemAmount {
            Objects.requireNonNull(material, "material");
        }
    }

    public record Goal(String id, int chapter, String kind, String argument, String title,
                       int target, int weightPct, int estimatedCostMin) {
    }

    public record ChoiceOption(ChoiceTier tier, String choice, String name, List<ItemAmount> items) {
        public ChoiceOption {
            items = List.copyOf(items);
        }
    }

    public record Chapter(int number, int era, String title, List<Integer> prerequisites,
                          List<Goal> goals, List<ItemAmount> pool, List<ChoiceOption> choices) {
        public Chapter {
            prerequisites = List.copyOf(prerequisites);
            goals = List.copyOf(goals);
            pool = List.copyOf(pool);
            choices = List.copyOf(choices);
        }

        /** Goal of this chapter by id, or null if the id does not belong to this chapter. */
        public Goal goal(String id) {
            for (Goal g : goals) {
                if (g.id().equals(id)) {
                    return g;
                }
            }
            return null;
        }

        /** The three options (engineering, equipment, memorial) of a tier; empty for NONE. */
        public List<ChoiceOption> choicesFor(ChoiceTier tier) {
            List<ChoiceOption> r = new ArrayList<>();
            for (ChoiceOption o : choices) {
                if (o.tier() == tier) {
                    r.add(o);
                }
            }
            return List.copyOf(r);
        }
    }

    // ------------------------------------------------------------------ plan

    private final List<Chapter> chapters;
    private final int goalCount;
    private final String rulesHash;
    private final String inputHash;
    private final boolean customMaterialValidation;
    private final List<String> referencedMaterials;

    private P2APlan(List<Chapter> chapters, int goalCount, String rulesHash, String inputHash,
                    boolean customMaterialValidation, List<String> referencedMaterials) {
        this.chapters = List.copyOf(chapters);
        this.goalCount = goalCount;
        this.rulesHash = rulesHash;
        this.inputHash = inputHash;
        this.customMaterialValidation = customMaterialValidation;
        this.referencedMaterials = List.copyOf(referencedMaterials);
    }

    public List<Chapter> chapters() {
        return chapters;
    }

    public Chapter chapter(int number) {
        if (number < 1 || number > CHAPTER_COUNT) {
            throw new IllegalArgumentException("unknown chapter: " + number);
        }
        return chapters.get(number - 1);
    }

    public int goalCount() {
        return goalCount;
    }

    /** Lower-case hex SHA-256 of the canonical, parsed rule data (line-ending independent). */
    public String rulesHash() {
        return rulesHash;
    }

    /** Lower-case hex SHA-256 over the four raw input byte arrays (labelled, length-prefixed). */
    public String inputHash() {
        return inputHash;
    }

    /** {@link #VALIDATION_FORMAT_ONLY} or {@link #VALIDATION_CALLER_PREDICATE}. */
    public String materialValidation() {
        return customMaterialValidation ? VALIDATION_CALLER_PREDICATE : VALIDATION_FORMAT_ONLY;
    }

    /** Sorted distinct materials used by pools, choice options and the fallback item. */
    public List<String> referencedMaterials() {
        return referencedMaterials;
    }

    // ------------------------------------------------------------------ reading

    public static P2APlan read(InputStream campaign, InputStream weights, InputStream pools,
                               InputStream choices) throws IOException {
        return read(campaign, weights, pools, choices, null);
    }

    /**
     * @param validateMaterial optional extra material check (true = accepted), applied to every pool,
     *                         choice and fallback material; null means format check only.
     * @throws IllegalArgumentException on any validation failure (message names table and line)
     */
    public static P2APlan read(InputStream campaign, InputStream weights, InputStream pools,
                               InputStream choices, Predicate<String> validateMaterial) throws IOException {
        byte[] campaignBytes = readAll(campaign, CAMPAIGN);
        byte[] weightsBytes = readAll(weights, WEIGHTS);
        byte[] poolsBytes = readAll(pools, POOLS);
        byte[] choicesBytes = readAll(choices, CHOICES);
        boolean custom = validateMaterial != null;
        Predicate<String> validator = custom ? validateMaterial : m -> true;
        if (!validator.test(FALLBACK_MATERIAL)) {
            throw bad("config", 0, "fallback material rejected by validator: " + FALLBACK_MATERIAL);
        }

        Map<Integer, ChapterDraft> drafts = parseCampaign(lines(campaignBytes, CAMPAIGN));
        int goalCount = parseWeights(lines(weightsBytes, WEIGHTS), drafts);
        parsePools(lines(poolsBytes, POOLS), drafts, validator);
        parseChoices(lines(choicesBytes, CHOICES), drafts, validator);

        List<Chapter> built = new ArrayList<>();
        for (ChapterDraft d : drafts.values()) {
            List<Goal> goals = new ArrayList<>();
            for (GoalDraft g : d.goals) {
                goals.add(new Goal(g.id, g.chapter, g.kind, g.argument, g.title, g.target, g.weight, g.cost));
            }
            List<ChoiceOption> opts = new ArrayList<>();
            for (ChoiceTier t : CHOICE_TIERS) {
                for (String c : CHOICE_IDS) {
                    opts.add(d.options.get(t.name() + "|" + c));
                }
            }
            built.add(new Chapter(d.number, d.era, d.title, d.prerequisites, goals, d.pool, opts));
        }

        TreeSet<String> materials = new TreeSet<>();
        materials.add(FALLBACK_MATERIAL);
        for (Chapter c : built) {
            for (ItemAmount a : c.pool()) {
                materials.add(a.material());
            }
            for (ChoiceOption o : c.choices()) {
                for (ItemAmount a : o.items()) {
                    materials.add(a.material());
                }
            }
        }

        String rules = sha256Hex(canonicalRules(built).getBytes(StandardCharsets.UTF_8));
        String input = inputHash(campaignBytes, weightsBytes, poolsBytes, choicesBytes);
        return new P2APlan(built, goalCount, rules, input, custom, new ArrayList<>(materials));
    }

    // ------------------------------------------------------------------ drafts

    private static final class GoalDraft {
        final String id;
        final int chapter;
        final String kind;
        final String argument;
        final String title;
        final int target;
        int weight;
        int cost;

        GoalDraft(String id, int chapter, String kind, String argument, String title, int target) {
            this.id = id;
            this.chapter = chapter;
            this.kind = kind;
            this.argument = argument;
            this.title = title;
            this.target = target;
        }
    }

    private static final class ChapterDraft {
        final int number;
        final int era;
        final String title;
        final List<Integer> prerequisites;
        final List<GoalDraft> goals = new ArrayList<>();
        final List<ItemAmount> pool = new ArrayList<>();
        final Map<String, ChoiceOption> options = new HashMap<>();

        ChapterDraft(int number, int era, String title, List<Integer> prerequisites) {
            this.number = number;
            this.era = era;
            this.title = title;
            this.prerequisites = prerequisites;
        }
    }

    // ------------------------------------------------------------------ campaign

    private static Map<Integer, ChapterDraft> parseCampaign(List<String> lines) {
        String table = CAMPAIGN;
        if (!lines.get(0).startsWith(CAMPAIGN_HEADER_PREFIX)) {
            throw bad(table, 1, "missing header comment starting with '" + CAMPAIGN_HEADER_PREFIX + "'");
        }
        Map<Integer, ChapterDraft> chapters = new TreeMap<>();
        Set<String> ids = new HashSet<>();
        int goals = 0;
        for (int i = 1; i < lines.size(); i++) {
            int ln = i + 1;
            String line = lines.get(i);
            if (line.indexOf('\t') >= 0) {
                throw bad(table, ln, "tab character not allowed");
            }
            String[] f = line.split("\\|", -1);
            clean(f, table, ln);
            switch (f[0]) {
                case "C" -> {
                    if (f.length != 5) {
                        throw bad(table, ln, "C record needs 5 fields");
                    }
                    int no = posInt(f[1], CHAPTER_COUNT, table, ln, "chapter");
                    if (chapters.containsKey(no)) {
                        throw bad(table, ln, "duplicate chapter " + no);
                    }
                    int era = posInt(f[2], MAX_ERA, table, ln, "era"); if(era!=(no-1)/4+1||no!=chapters.size()+1) throw bad(table,ln,"era or chapter order");
                    String title = text(f[3], MAX_TEXT_LENGTH, table, ln, "title");
                    List<Integer> prereq = new ArrayList<>();
                    if (!f[4].isEmpty()) {
                        int last = 0;
                        for (String p : f[4].split(",", -1)) {
                            int pc = posInt(p, CHAPTER_COUNT, table, ln, "prerequisite");
                            if (pc >= no || !chapters.containsKey(pc) || chapters.get(pc).era!=era) {
                                throw bad(table, ln, "prerequisite " + pc + " must be lower than chapter " + no);
                            }
                            if (pc <= last) {
                                throw bad(table, ln, "prerequisites must be strictly ascending");
                            }
                            last = pc;
                            prereq.add(pc);
                        }
                    }
                    chapters.put(no, new ChapterDraft(no, era, title, prereq));
                }
                case "G" -> {
                    if (f.length != 7) {
                        throw bad(table, ln, "G record needs 7 fields");
                    }
                    int no = posInt(f[1], CHAPTER_COUNT, table, ln, "chapter");
                    ChapterDraft cd = chapters.get(no);
                    if (cd == null) {
                        throw bad(table, ln, "chapter " + no + " not declared by a preceding C record");
                    }
                    String id = match(ID, f[2], table, ln, "goal id");
                    if (!ids.add(id)) {
                        throw bad(table, ln, "duplicate goal id " + id);
                    }
                    String title = text(f[3], MAX_TEXT_LENGTH, table, ln, "goal title");
                    String kind = match(KIND, f[4], table, ln, "kind"); if (!Set.of("donate","sf","medicine","place","sfplace","harvest","kill","visit","airdrop","voyage").contains(kind)) throw bad(table,ln,"unsupported goal kind");
                    String argument = match(ARGUMENT, f[5], table, ln, "argument");
                    int target = posInt(f[6], MAX_TARGET, table, ln, "target");
                    cd.goals.add(new GoalDraft(id, no, kind, argument, title, target));
                    goals++;
                }
                default -> throw bad(table, ln, "unknown record type '" + f[0] + "'");
            }
        }
        if (chapters.size() != CHAPTER_COUNT) {
            throw bad(table, 0, "expected " + CHAPTER_COUNT + " chapters but found " + chapters.size());
        }
        for (ChapterDraft c : chapters.values()) {
            if (c.goals.isEmpty()) {
                throw bad(table, 0, "chapter " + c.number + " has no goals");
            }
        }
        if (goals != GOAL_COUNT) {
            throw bad(table, 0, "expected " + GOAL_COUNT + " goals but found " + goals);
        }
        return chapters;
    }

    // ------------------------------------------------------------------ weights

    private static int parseWeights(List<String> lines, Map<Integer, ChapterDraft> chapters) {
        String table = WEIGHTS;
        if (!lines.get(0).equals(WEIGHTS_HEADER)) {
            throw bad(table, 1, "unexpected header");
        }
        Map<String, GoalDraft> byId = new HashMap<>();
        for (ChapterDraft c : chapters.values()) {
            for (GoalDraft g : c.goals) {
                byId.put(g.id, g);
            }
        }
        Set<String> seen = new HashSet<>();
        for (int i = 1; i < lines.size(); i++) {
            int ln = i + 1;
            String[] f = tsv(lines.get(i), 6, table, ln);
            GoalDraft g = byId.get(f[0]);
            if (g == null) {
                throw bad(table, ln, "undefined goal id '" + f[0] + "'");
            }
            if (!seen.add(f[0])) {
                throw bad(table, ln, "duplicate goal id " + f[0]);
            }
            int chapter = posInt(f[1], CHAPTER_COUNT, table, ln, "chapter");
            if (chapter != g.chapter) {
                throw bad(table, ln, "chapter mismatch for " + g.id);
            }
            if (!f[2].equals(g.kind)) {
                throw bad(table, ln, "kind mismatch for " + g.id);
            }
            int target = posInt(f[3], MAX_TARGET, table, ln, "target");
            if (target != g.target) {
                throw bad(table, ln, "target mismatch for " + g.id);
            }
            g.weight = posInt(f[4], WEIGHT_TOTAL, table, ln, "weight_pct");
            g.cost = posInt(f[5], MAX_COST_MIN, table, ln, "estimated_cost_min");
        }
        if (seen.size() != byId.size()) {
            for (String id : byId.keySet()) {
                if (!seen.contains(id)) {
                    throw bad(table, 0, "missing weight row for goal " + id);
                }
            }
        }
        for (ChapterDraft c : chapters.values()) {
            int sum = 0;
            for (GoalDraft g : c.goals) {
                sum += g.weight;
            }
            if (sum != WEIGHT_TOTAL) {
                throw bad(table, 0, "chapter " + c.number + " weights sum to " + sum + ", expected " + WEIGHT_TOTAL);
            }
        }
        return byId.size();
    }

    // ------------------------------------------------------------------ pools

    private static void parsePools(List<String> lines, Map<Integer, ChapterDraft> chapters,
                                   Predicate<String> validator) {
        String table = POOLS;
        if (!lines.get(0).equals(POOLS_HEADER)) {
            throw bad(table, 1, "unexpected header");
        }
        Set<String> seen = new HashSet<>();
        for (int i = 1; i < lines.size(); i++) {
            int ln = i + 1;
            String[] f = tsv(lines.get(i), 3, table, ln);
            int no = posInt(f[0], CHAPTER_COUNT, table, ln, "chapter");
            ChapterDraft c = chapters.get(no);
            if (c == null) {
                throw bad(table, ln, "unknown chapter " + no);
            }
            String material = material(f[1], table, ln, validator);
            if (!seen.add(no + "|" + material)) {
                throw bad(table, ln, "duplicate material " + material + " in chapter " + no);
            }
            int qty = posInt(f[2], MAX_POOL_QUANTITY, table, ln, "quantity");
            if (c.pool.size() >= MAX_POOL_MATERIALS) {
                throw bad(table, ln, "too many pool materials in chapter " + no);
            }
            c.pool.add(new ItemAmount(material, qty));
        }
        for (ChapterDraft c : chapters.values()) {
            if (c.pool.isEmpty()) {
                throw bad(table, 0, "chapter " + c.number + " has an empty pool");
            }
        }
    }

    // ------------------------------------------------------------------ choices

    private static void parseChoices(List<String> lines, Map<Integer, ChapterDraft> chapters,
                                     Predicate<String> validator) {
        String table = CHOICES;
        if (!lines.get(0).equals(CHOICES_HEADER)) {
            throw bad(table, 1, "unexpected header");
        }
        for (int i = 1; i < lines.size(); i++) {
            int ln = i + 1;
            String[] f = tsv(lines.get(i), 5, table, ln);
            int no = posInt(f[0], CHAPTER_COUNT, table, ln, "chapter");
            ChapterDraft c = chapters.get(no);
            if (c == null) {
                throw bad(table, ln, "unknown chapter " + no);
            }
            ChoiceTier tier;
            if (f[1].equals("STANDARD")) {
                tier = ChoiceTier.STANDARD;
            } else if (f[1].equals("MAJOR")) {
                tier = ChoiceTier.MAJOR;
            } else {
                throw bad(table, ln, "tier must be STANDARD or MAJOR: '" + f[1] + "'");
            }
            if (!CHOICE_IDS.contains(f[2])) {
                throw bad(table, ln, "choice must be one of " + CHOICE_IDS + ": '" + f[2] + "'");
            }
            String name = text(f[3], MAX_NAME_LENGTH, table, ln, "name");
            List<ItemAmount> items = parseItems(f[4], table, ln, validator);
            String key = tier.name() + "|" + f[2];
            if (c.options.containsKey(key)) {
                throw bad(table, ln, "duplicate option " + key + " in chapter " + no);
            }
            c.options.put(key, new ChoiceOption(tier, f[2], name, items));
        }
        for (ChapterDraft c : chapters.values()) {
            if (c.options.size() != CHOICE_TIERS.size() * CHOICE_IDS.size()) {
                throw bad(table, 0, "chapter " + c.number + " must have exactly 2 tiers x 3 choices, found "
                        + c.options.size());
            }
        }
    }

    private static List<ItemAmount> parseItems(String s, String table, int ln, Predicate<String> validator) {
        String[] parts = s.split(" ", -1);
        if (parts.length > MAX_OPTION_ITEMS) {
            throw bad(table, ln, "too many items in option (max " + MAX_OPTION_ITEMS + ")");
        }
        List<ItemAmount> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String part : parts) {
            int colon = part.indexOf(':');
            if (colon <= 0 || colon != part.lastIndexOf(':')) {
                throw bad(table, ln, "item must be MATERIAL:QUANTITY separated by single spaces: '" + part + "'");
            }
            String material = material(part.substring(0, colon), table, ln, validator);
            int qty = posInt(part.substring(colon + 1), MAX_ITEM_QUANTITY, table, ln, "item quantity");
            if (!seen.add(material)) {
                throw bad(table, ln, "duplicate material in option: " + material);
            }
            out.add(new ItemAmount(material, qty));
        }
        return out;
    }

    // ------------------------------------------------------------------ low-level helpers

    static IllegalArgumentException bad(String table, int line, String message) {
        return new IllegalArgumentException(table + (line > 0 ? ":" + line : "") + ": " + message);
    }

    private static byte[] readAll(InputStream in, String table) throws IOException {
        Objects.requireNonNull(in, table + " stream");
        byte[] data = in.readNBytes(MAX_INPUT_BYTES + 1);
        if (data.length > MAX_INPUT_BYTES) {
            throw bad(table, 0, "input larger than " + MAX_INPUT_BYTES + " bytes");
        }
        return data;
    }

    /** Strict UTF-8 decode; LF or CRLF terminators; one leading BOM tolerated; no blank lines. */
    private static List<String> lines(byte[] data, String table) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            throw bad(table, 0, "not valid UTF-8");
        }
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        if (text.isEmpty()) {
            throw bad(table, 0, "empty input");
        }
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                out.add(text.substring(start, i));
                start = i + 1;
            }
        }
        if (start < text.length()) {
            out.add(text.substring(start));
        }
        for (int i = 0; i < out.size(); i++) {
            String line = out.get(i);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (line.isEmpty()) {
                throw bad(table, i + 1, "blank line");
            }
            for (int k = 0; k < line.length(); k++) {
                char ch = line.charAt(k);
                if ((ch < 0x20 && ch != '\t') || ch == 0x7F) {
                    throw bad(table, i + 1, "control character not allowed");
                }
            }
            out.set(i, line);
        }
        return out;
    }

    private static String[] tsv(String line, int expected, String table, int ln) {
        String[] f = line.split("\t", -1);
        if (f.length != expected) {
            throw bad(table, ln, "expected " + expected + " fields but found " + f.length);
        }
        clean(f, table, ln);
        for (String s : f) {
            if (s.isEmpty()) {
                throw bad(table, ln, "empty field");
            }
        }
        return f;
    }

    private static void clean(String[] fields, String table, int ln) {
        for (String s : fields) {
            if (!s.equals(s.strip())) {
                throw bad(table, ln, "field has leading/trailing whitespace: '" + s + "'");
            }
        }
    }

    private static int posInt(String s, int max, String table, int ln, String name) {
        if (!POS_INT.matcher(s).matches()) {
            throw bad(table, ln, name + " must be a positive integer (no sign/leading zeros): '" + s + "'");
        }
        long v = Long.parseLong(s);
        if (v > max) {
            throw bad(table, ln, name + " out of range 1.." + max + ": " + s);
        }
        return (int) v;
    }

    private static String match(Pattern p, String s, String table, int ln, String name) {
        if (!p.matcher(s).matches()) {
            throw bad(table, ln, "invalid " + name + ": '" + s + "'");
        }
        return s;
    }

    private static String text(String s, int max, String table, int ln, String name) {
        if (s.isEmpty() || s.length() > max || s.contains("|")) {
            throw bad(table, ln, name + " must be 1.." + max + " characters");
        }
        return s;
    }

    private static String material(String s, String table, int ln, Predicate<String> validator) {
        if (!MATERIAL.matcher(s).matches()) {
            throw bad(table, ln, "invalid material (expected [A-Z0-9_]+): '" + s + "'");
        }
        if (!validator.test(s)) {
            throw bad(table, ln, "material rejected by validator: " + s);
        }
        return s;
    }

    // ------------------------------------------------------------------ hashing

    private static String canonicalRules(List<Chapter> chapters) {
        StringBuilder sb = new StringBuilder();
        sb.append(RULES_VERSION).append('\n');
        sb.append("score=sum(weight*qty/target);tiers=STANDARD>=").append(ChoiceTier.STANDARD_MIN_POINTS)
                .append(",MAJOR>=").append(ChoiceTier.MAJOR_MIN_POINTS)
                .append(";pool=largest-remainder(remainder-desc,uuid-string-asc)")
                .append(";fallback=").append(FALLBACK_MATERIAL).append(':').append(FALLBACK_QUANTITY)
                .append(";fallbackMaxPlayers=").append(FALLBACK_MAX_PLAYERS).append('\n');
        for (Chapter c : chapters) {
            sb.append("C|").append(c.number()).append('|').append(c.era()).append('|').append(c.title())
                    .append('|').append(c.prerequisites()).append('\n');
            for (Goal g : c.goals()) {
                sb.append("G|").append(g.id()).append('|').append(g.chapter()).append('|').append(g.kind())
                        .append('|').append(g.argument()).append('|').append(g.title()).append('|')
                        .append(g.target()).append('|').append(g.weightPct()).append('|')
                        .append(g.estimatedCostMin()).append('\n');
            }
            for (ItemAmount a : c.pool()) {
                sb.append("P|").append(c.number()).append('|').append(a.material()).append('|')
                        .append(a.quantity()).append('\n');
            }
            for (ChoiceOption o : c.choices()) {
                sb.append("O|").append(c.number()).append('|').append(o.tier()).append('|').append(o.choice())
                        .append('|').append(o.name()).append('|').append(itemsText(o.items())).append('\n');
            }
        }
        return sb.toString();
    }

    static String itemsText(List<ItemAmount> items) {
        StringBuilder sb = new StringBuilder();
        for (ItemAmount a : items) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(a.material()).append(':').append(a.quantity());
        }
        return sb.toString();
    }

    private static String inputHash(byte[] campaign, byte[] weights, byte[] pools, byte[] choices) {
        MessageDigest md = sha256();
        String[] labels = {CAMPAIGN, WEIGHTS, POOLS, CHOICES};
        byte[][] data = {campaign, weights, pools, choices};
        for (int i = 0; i < labels.length; i++) {
            md.update((labels[i] + "\n" + data[i].length + "\n").getBytes(StandardCharsets.UTF_8));
            md.update(data[i]);
            md.update((byte) '\n');
        }
        return HexFormat.of().formatHex(md.digest());
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static String sha256Hex(byte[] data) {
        return HexFormat.of().formatHex(sha256().digest(data));
    }
}
