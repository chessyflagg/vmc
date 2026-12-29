package io.wasteland.progression;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Single declarative source for the approved P4 first-batch supplement:
 * research-cost reductions, native item settings, the two narrow combat enhancements,
 * scenario equipment tips and personal industrial milestones.
 *
 * <p>The same JSON resource is copied byte-for-byte to the web guide (sync-industrial-guide.py),
 * read by the config patch script (tools/p4-native-config-patch.py) and loaded here for
 * gameplay/menu. Any malformed or unexpected value fails closed (returns null / throws for parse).</p>
 */
final class P4SupplementData {
    static final String RESOURCE = "/p4-supplement.json";
    static final int BOTTLE_XP = 21;
    static final Set<String> EXPECTED_RESEARCH = Set.of(
            "smelters_pickaxe", "lumber_axe", "hazmat_suit", "slime_steel_armor", "blade_of_vampires",
            "explosive_tools", "pickaxe_of_the_seeker", "cobalt_pickaxe", "pickaxe_of_vein_mining");
    static final Set<String> EXPECTED_SETTINGS = Set.of(
            "PICKAXE_OF_THE_SEEKER.max-range", "PICKAXE_OF_VEIN_MINING.max-blocks");
    static final List<String> EXPECTED_MILESTONES = List.of(
            "workshop_prep_1", "workshop_prep_2", "first_power", "auto_processing_4",
            "cargo_starter", "first_cargo_transfer");
    static final Set<String> REQUIREMENT_TYPES = Set.of(
            "quest", "research", "proof_power", "proof_batches", "proof_cargo");

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_:.-]{1,64}");
    private static final Pattern MILESTONE_ID = Pattern.compile("[a-z0-9_]{1,40}");
    private static final Pattern SLOT = Pattern.compile("HEAD|CHEST|LEGS|FEET");

    record ResearchCost(String key, String name, int from, int to) {}
    record ItemSetting(String item, String setting, String name, int from, int to) {
        String path() { return item + "." + setting; }
    }
    record CombatSlot(String slot, String itemId, String name) {}
    record VampireBlade(String itemId, String name, double damageBonus, double maxFlatBonus, String description) {}
    record SlimeSteel(String name, double perPiece, int maxPieces, String description, List<CombatSlot> slots) {}
    record EquipmentTip(String name, String itemId, String search, String scenario, String note) {}
    record RewardItem(String kind, String id, int amount, String name) {
        boolean slimefun() { return "SLIMEFUN".equals(kind); }
    }
    record Rewards(int xp, List<RewardItem> items) {}
    record Milestone(String id, int step, String title, String icon, String requirement,
                     String requirementType, String questId, List<String> research,
                     String note, Rewards rewards) {}
    record Spec(int schema, String title, String intro, Map<String, String> researchNames,
                List<ResearchCost> researchCosts, List<ItemSetting> itemSettings,
                VampireBlade vampireBlade, SlimeSteel slimeSteel,
                List<EquipmentTip> equipmentTips, List<Milestone> milestones) {
        Milestone milestone(String id) {
            for (Milestone m : milestones) if (m.id().equals(id)) return m;
            return null;
        }
        String rewardText(Rewards rewards) {
            List<String> parts = new ArrayList<>();
            if (rewards.xp() > 0) parts.add(rewards.xp() + " 经验点（研究经验瓶×" + (rewards.xp() / BOTTLE_XP) + "）");
            for (RewardItem item : rewards.items()) parts.add(item.name() + "×" + item.amount());
            return String.join(" · ", parts);
        }
        String researchName(String key) {
            return researchNames.getOrDefault(key, key);
        }
    }

    private static final Spec RESOURCE_SPEC = loadResource();

    private P4SupplementData() {}

    static Spec data() { return RESOURCE_SPEC; }

    static Spec loadResource() {
        try (InputStream in = P4SupplementData.class.getResourceAsStream(RESOURCE)) {
            if (in == null) return null;
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return parse(json);
        } catch (Exception ex) {
            return null;
        }
    }

    /** Strict parse+validate. Throws IllegalArgumentException on any missing/extra/unexpected field. */
    static Spec parse(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        requireKeys(root, Set.of("schema", "title", "intro", "researchNames", "researchCosts",
                "itemSettings", "combat", "equipmentTips", "milestones"));
        int schema = integer(root, "schema");
        if (schema != 1) throw new IllegalArgumentException("unsupported schema " + schema);

        Map<String, String> researchNames = new LinkedHashMap<>();
        JsonObject names = obj(root, "researchNames");
        for (String key : names.keySet()) researchNames.put(key, string(names, key));
        for (String required : List.of("copper_wire", "electric_motor", "gilded_iron", "cargo_basics", "cargo_nodes"))
            if (!researchNames.containsKey(required)) throw new IllegalArgumentException("missing research name " + required);

        List<ResearchCost> costs = new ArrayList<>();
        Set<String> seenCosts = new HashSet<>();
        for (JsonElement el : array(root, "researchCosts")) {
            JsonObject o = el.getAsJsonObject();
            requireKeys(o, Set.of("key", "name", "from", "to"));
            String key = string(o, "key");
            int from = integer(o, "from"), to = integer(o, "to");
            if (!EXPECTED_RESEARCH.contains(key) || !seenCosts.add(key) || from <= to || to <= 0)
                throw new IllegalArgumentException("invalid research cost " + key);
            costs.add(new ResearchCost(key, string(o, "name"), from, to));
        }
        if (!seenCosts.equals(EXPECTED_RESEARCH)) throw new IllegalArgumentException("research cost set mismatch");

        List<ItemSetting> settings = new ArrayList<>();
        Set<String> seenSettings = new HashSet<>();
        for (JsonElement el : array(root, "itemSettings")) {
            JsonObject o = el.getAsJsonObject();
            requireKeys(o, Set.of("item", "setting", "name", "from", "to"));
            ItemSetting s = new ItemSetting(string(o, "item"), string(o, "setting"), string(o, "name"),
                    integer(o, "from"), integer(o, "to"));
            if (!EXPECTED_SETTINGS.contains(s.path()) || !seenSettings.add(s.path()) || s.from() >= s.to() || s.from() <= 0)
                throw new IllegalArgumentException("invalid item setting " + s.path());
            settings.add(s);
        }
        if (!seenSettings.equals(EXPECTED_SETTINGS)) throw new IllegalArgumentException("item setting set mismatch");

        JsonObject combat = obj(root, "combat");
        requireKeys(combat, Set.of("vampireBlade", "slimeSteel"));
        JsonObject vb = obj(combat, "vampireBlade");
        requireKeys(vb, Set.of("itemId", "name", "damageBonus", "maxFlatBonus", "description"));
        VampireBlade vampireBlade = new VampireBlade(string(vb, "itemId"), string(vb, "name"),
                number(vb, "damageBonus"), number(vb, "maxFlatBonus"), string(vb, "description"));
        if (!"BLADE_OF_VAMPIRES".equals(vampireBlade.itemId())
                || vampireBlade.damageBonus() <= 0 || vampireBlade.damageBonus() > 1
                || vampireBlade.maxFlatBonus() <= 0 || vampireBlade.maxFlatBonus() > 10)
            throw new IllegalArgumentException("invalid vampire blade combat spec");
        JsonObject ss = obj(combat, "slimeSteel");
        requireKeys(ss, Set.of("name", "perPiece", "maxPieces", "description", "slots"));
        List<CombatSlot> slots = new ArrayList<>();
        Set<String> seenSlots = new HashSet<>();
        for (JsonElement el : array(ss, "slots")) {
            JsonObject o = el.getAsJsonObject();
            requireKeys(o, Set.of("slot", "itemId", "name"));
            CombatSlot slot = new CombatSlot(string(o, "slot"), string(o, "itemId"), string(o, "name"));
            if (!SLOT.matcher(slot.slot()).matches() || !seenSlots.add(slot.slot()) || !validId(slot.itemId()))
                throw new IllegalArgumentException("invalid slime steel slot " + slot.slot());
            slots.add(slot);
        }
        SlimeSteel slimeSteel = new SlimeSteel(string(ss, "name"), number(ss, "perPiece"),
                integer(ss, "maxPieces"), string(ss, "description"), List.copyOf(slots));
        if (seenSlots.size() != 4 || slimeSteel.maxPieces() != 4 || slimeSteel.perPiece() <= 0
                || slimeSteel.perPiece() > 0.25 || slimeSteel.maxPieces() * slimeSteel.perPiece() >= 1.0)
            throw new IllegalArgumentException("invalid slime steel combat spec");
        Map<String, String> expectedSlotIds = Map.of(
                "HEAD", "SLIME_STEEL_HELMET", "CHEST", "SLIME_STEEL_CHESTPLATE",
                "LEGS", "SLIME_STEEL_LEGGINGS", "FEET", "SLIME_STEEL_BOOTS");
        for (CombatSlot slot : slots)
            if (!expectedSlotIds.get(slot.slot()).equals(slot.itemId()))
                throw new IllegalArgumentException("unexpected slime steel id for " + slot.slot());

        List<EquipmentTip> tips = new ArrayList<>();
        for (JsonElement el : array(root, "equipmentTips")) {
            JsonObject o = el.getAsJsonObject();
            requireKeys(o, Set.of("name", "itemId", "search", "scenario", "note"));
            EquipmentTip tip = new EquipmentTip(string(o, "name"), string(o, "itemId"),
                    string(o, "search"), string(o, "scenario"), string(o, "note"));
            if (tip.name().isBlank() || tip.search().isBlank() || tip.scenario().isBlank() || tip.note().isBlank()
                    || tip.search().length() > 24 || !validId(tip.itemId()))
                throw new IllegalArgumentException("invalid equipment tip " + tip.name());
            tips.add(tip);
        }
        if (tips.isEmpty() || tips.size() > 12) throw new IllegalArgumentException("equipment tip count");

        List<Milestone> milestones = new ArrayList<>();
        Set<String> seenMilestones = new HashSet<>();
        for (JsonElement el : array(root, "milestones")) {
            JsonObject o = el.getAsJsonObject();
            requireKeys(o, Set.of("id", "step", "title", "icon", "requirement", "requirementType",
                    "questId", "research", "note", "rewards"));
            String id = string(o, "id");
            if (!MILESTONE_ID.matcher(id).matches() || !seenMilestones.add(id))
                throw new IllegalArgumentException("invalid milestone id " + id);
            int step = integer(o, "step");
            if (step < 1 || step > 3) throw new IllegalArgumentException("invalid step " + step);
            String icon = string(o, "icon");
            if (!validId(icon)) throw new IllegalArgumentException("invalid icon " + icon);
            String requirementType = string(o, "requirementType");
            if (!REQUIREMENT_TYPES.contains(requirementType)) throw new IllegalArgumentException("requirementType " + requirementType);
            String questId = string(o, "questId");
            List<String> research = new ArrayList<>();
            for (JsonElement r : array(o, "research")) {
                String key = r.getAsString();
                if (!researchNames.containsKey(key)) throw new IllegalArgumentException("unknown research " + key);
                research.add(key);
            }
            if ("quest".equals(requirementType) && !questId.matches("vol[0-9]{2}"))
                throw new IllegalArgumentException("quest milestone needs questId " + id);
            if ("research".equals(requirementType) && research.isEmpty())
                throw new IllegalArgumentException("research milestone needs research " + id);
            if (!"quest".equals(requirementType) && !questId.isEmpty())
                throw new IllegalArgumentException("unexpected questId " + id);
            if (!"research".equals(requirementType) && !research.isEmpty())
                throw new IllegalArgumentException("unexpected research list " + id);

            JsonObject rw = obj(o, "rewards");
            requireKeys(rw, Set.of("xp", "items"));
            int xp = integer(rw, "xp");
            if (xp < 0 || xp > 1260 || xp % BOTTLE_XP != 0)
                throw new IllegalArgumentException("xp must be a multiple of " + BOTTLE_XP + " for " + id);
            List<RewardItem> items = new ArrayList<>();
            Set<String> itemIds = new HashSet<>();
            for (JsonElement itemEl : array(rw, "items")) {
                JsonObject io = itemEl.getAsJsonObject();
                requireKeys(io, Set.of("kind", "id", "amount", "name"));
                String kind = string(io, "kind");
                if (!"VANILLA".equals(kind) && !"SLIMEFUN".equals(kind))
                    throw new IllegalArgumentException("invalid reward kind " + kind);
                String itemId = string(io, "id");
                int amount = integer(io, "amount");
                if (!validId(itemId) || amount < 1 || amount > 64 || !itemIds.add(kind + ":" + itemId))
                    throw new IllegalArgumentException("invalid reward item " + itemId + " in " + id);
                String name = string(io, "name");
                if (name.isBlank()) throw new IllegalArgumentException("missing reward item name " + itemId);
                items.add(new RewardItem(kind, itemId, amount, name));
            }
            if (xp == 0 && items.isEmpty()) throw new IllegalArgumentException("empty rewards for " + id);
            milestones.add(new Milestone(id, step, string(o, "title"), icon, string(o, "requirement"),
                    requirementType, questId, List.copyOf(research), string(o, "note"),
                    new Rewards(xp, List.copyOf(items))));
        }
        if (!seenMilestones.equals(new HashSet<>(EXPECTED_MILESTONES)))
            throw new IllegalArgumentException("milestone set mismatch");
        return new Spec(schema, string(root, "title"), string(root, "intro"), Map.copyOf(researchNames),
                List.copyOf(costs), List.copyOf(settings), vampireBlade, slimeSteel,
                List.copyOf(tips), List.copyOf(milestones));
    }

    private static boolean validId(String s) {
        return s != null && ID.matcher(s).matches();
    }

    private static void requireKeys(JsonObject o, Set<String> expected) {
        if (o == null || !o.keySet().equals(expected))
            throw new IllegalArgumentException("unexpected keys " + (o == null ? "null" : o.keySet()) + " expected " + expected);
    }

    private static JsonObject obj(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonObject()) throw new IllegalArgumentException("missing object " + key);
        return e.getAsJsonObject();
    }

    private static JsonArray array(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonArray()) throw new IllegalArgumentException("missing array " + key);
        return e.getAsJsonArray();
    }

    private static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("missing string " + key);
        return e.getAsString();
    }

    private static int integer(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("missing int " + key);
        double d = e.getAsDouble();
        int i = e.getAsInt();
        if (d != i) throw new IllegalArgumentException("non-integer " + key);
        return i;
    }

    private static double number(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("missing number " + key);
        double d = e.getAsDouble();
        if (!Double.isFinite(d)) throw new IllegalArgumentException("non-finite " + key);
        return d;
    }
}
