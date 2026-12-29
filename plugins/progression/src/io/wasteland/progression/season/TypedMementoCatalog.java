package io.wasteland.progression.season;

import java.util.*;

/**
 * Explicit known chapter memento catalog for all four eras (C1-C16).
 *
 * Security invariants:
 * - Only explicitly registered memento IDs may be materialized into authentic custom ItemStacks.
 * - Arbitrary or unknown memento keys return Optional.empty() (fail-closed; NEVER guessed as a vanilla Material).
 * - Carries zero OP/admin privilege; pure commemorative ItemStack metadata + non-privilege PDC tags.
 */
public final class TypedMementoCatalog {
    private TypedMementoCatalog() {}

    public record MementoSpec(
            String mementoId,
            int expectedChapterId,
            String baseMaterialName,
            String defaultDisplayNameZh,
            String subtitleZh) {}

    public static final Map<String, MementoSpec> KNOWN_MEMENTOS;

    static {
        Map<String, MementoSpec> m = new LinkedHashMap<>();
        m.put("MEMENTO_CAMP_BANNER", new MementoSpec(
                "MEMENTO_CAMP_BANNER", 1, "WHITE_BANNER",
                "营地立足徽章（展示）", "时代 I · 第1章 营地立足 纪念旗帜"));
        m.put("MEMENTO_GRANARY_BANNER", new MementoSpec(
                "MEMENTO_GRANARY_BANNER", 2, "YELLOW_BANNER",
                "粮仓配给点资格与粮仓旗帜（展示）", "时代 I · 第2章 幸存者粮仓 纪念旗帜"));
        m.put("MEMENTO_RESCUE_MEDAL", new MementoSpec(
                "MEMENTO_RESCUE_MEDAL", 3, "RED_BANNER",
                "救援队勋章（展示）", "时代 I · 第3章 战地救援 纪念勋章"));
        m.put("MEMENTO_ERA1_MONUMENT", new MementoSpec(
                "MEMENTO_ERA1_MONUMENT", 4, "CYAN_BANNER",
                "时代 I 纪念碑铭刻", "时代 I · 第4章 第一束信号 终章纪念"));
        m.put("MEMENTO_WORKSHOP_BADGE", new MementoSpec("MEMENTO_WORKSHOP_BADGE", 5, "IRON_NUGGET", "冶炼工坊徽记", "时代 II · 第5章 冶炼工坊"));
        m.put("MEMENTO_POWER_HUB_BANNER", new MementoSpec("MEMENTO_POWER_HUB_BANNER", 6, "BLUE_BANNER", "营地灯火纪念旗", "时代 II · 第6章 点亮营地"));
        m.put("MEMENTO_JOINT_TEAM_MEDAL", new MementoSpec("MEMENTO_JOINT_TEAM_MEDAL", 7, "GOLD_NUGGET", "工匠与医疗队勋章", "时代 II · 第7章 工匠与医疗队"));
        m.put("MEMENTO_ERA2_SUPPLY_MONUMENT", new MementoSpec("MEMENTO_ERA2_SUPPLY_MONUMENT", 8, "COMPASS", "补给航线纪念罗盘", "时代 II · 第8章 第一条补给航线"));
        m.put("MEMENTO_INDUSTRIAL_PLAZA_BANNER", new MementoSpec("MEMENTO_INDUSTRIAL_PLAZA_BANNER", 9, "GRAY_BANNER", "工业广场纪念旗", "时代 III · 第9章 工业化生产"));
        m.put("MEMENTO_AUTOMATION_BADGE", new MementoSpec("MEMENTO_AUTOMATION_BADGE", 10, "NAME_TAG", "自动化网络工程徽章", "时代 III · 第10章 自动化网络"));
        m.put("MEMENTO_FROST_SAMPLE_BOOK", new MementoSpec("MEMENTO_FROST_SAMPLE_BOOK", 11, "BOOK", "冰封矿井样本册", "时代 III · 第11章 冰封矿井"));
        m.put("MEMENTO_ERA3_FLEET_BANNER", new MementoSpec("MEMENTO_ERA3_FLEET_BANNER", 12, "LIGHT_BLUE_BANNER", "救援船队纪念旗", "时代 III · 第12章 救援船队"));
        m.put("MEMENTO_GRID_EMBLEM", new MementoSpec("MEMENTO_GRID_EMBLEM", 13, "CLOCK", "废土电网纪念仪表", "时代 IV · 第13章 废土电网"));
        m.put("MEMENTO_RESEARCH_LOG", new MementoSpec("MEMENTO_RESEARCH_LOG", 14, "BOOK", "战地科研日志", "时代 IV · 第14章 战地科研"));
        m.put("MEMENTO_EXPEDITION_FLAG", new MementoSpec("MEMENTO_EXPEDITION_FLAG", 15, "GREEN_BANNER", "联合远征纪念旗", "时代 IV · 第15章 联合远征"));
        m.put("MEMENTO_DAWN_MONUMENT", new MementoSpec("MEMENTO_DAWN_MONUMENT", 16, "AMETHYST_SHARD", "黎明纪念碑铭刻", "时代 IV · 第16章 黎明计划"));
        // Separate high-tier displays; native locked choice delivery still needs its existing receipt path.
        m.put("MEMENTO_POWER_HUB_TROPHY", new MementoSpec("MEMENTO_POWER_HUB_TROPHY", 6, "AMETHYST_SHARD", "电网功勋结晶", "点亮营地 · 高档选奖纪念物"));
        m.put("MEMENTO_FROST_CORE_TROPHY", new MementoSpec("MEMENTO_FROST_CORE_TROPHY", 11, "AMETHYST_SHARD", "寒霜核心陈列品", "冰封矿井 · 高档选奖纪念物"));
        m.put("MEMENTO_DAWN_CROWN_TROPHY", new MementoSpec("MEMENTO_DAWN_CROWN_TROPHY", 16, "GOLD_NUGGET", "黎明冠冕收藏徽记", "黎明计划 · 高档选奖纪念物"));
        m.put("MEMENTO_CAMP_SIGNAL_LAMP", new MementoSpec("MEMENTO_CAMP_SIGNAL_LAMP", 1, "LANTERN", "开拓者信号灯", "营地立足 · 首批开拓者的收藏"));
        m.put("MEMENTO_GRANARY_BASKET", new MementoSpec("MEMENTO_GRANARY_BASKET", 2, "HAY_BLOCK", "丰收粮仓纪念束", "幸存者粮仓 · 可在展示框收藏"));
        m.put("MEMENTO_FIELD_MEDIC_CASE", new MementoSpec("MEMENTO_FIELD_MEDIC_CASE", 3, "WHITE_SHULKER_BOX", "战地救援纪念箱", "战地救援 · 限定收藏（可作普通收纳）"));
        m.put("MEMENTO_FIRST_SIGNAL_RADIO", new MementoSpec("MEMENTO_FIRST_SIGNAL_RADIO", 4, "CLOCK", "第一束信号纪念钟", "应急哨点 · 信号恢复纪念"));
        m.put("MEMENTO_FOUNDRY_ANVIL", new MementoSpec("MEMENTO_FOUNDRY_ANVIL", 5, "ANVIL", "工坊纪念砧", "冶炼工坊 · 工匠收藏"));
        m.put("MEMENTO_FIELD_TEAM_BADGE", new MementoSpec("MEMENTO_FIELD_TEAM_BADGE", 7, "GOLD_INGOT", "工医协作金章", "工匠与医疗队 · 联队收藏"));
        m.put("MEMENTO_SUPPLY_ROUTE_CHART", new MementoSpec("MEMENTO_SUPPLY_ROUTE_CHART", 8, "COMPASS", "航线先锋罗盘", "第一条补给航线 · 航海收藏"));
        m.put("MEMENTO_FACTORY_GEAR", new MementoSpec("MEMENTO_FACTORY_GEAR", 9, "COPPER_BULB", "工厂动力核心", "工业化生产 · 工业收藏"));
        m.put("MEMENTO_NETWORK_NODE", new MementoSpec("MEMENTO_NETWORK_NODE", 10, "REDSTONE_BLOCK", "自动化网络纪念节点", "自动化网络 · 工程收藏"));
        m.put("MEMENTO_FLEET_SPYGLASS", new MementoSpec("MEMENTO_FLEET_SPYGLASS", 12, "SPYGLASS", "救援船队望远镜", "救援船队 · 航行收藏"));
        m.put("MEMENTO_GRID_BEACON", new MementoSpec("MEMENTO_GRID_BEACON", 13, "END_ROD", "电网曙光灯芯", "废土电网 · 终局工程收藏"));
        m.put("MEMENTO_RESEARCH_SAMPLE", new MementoSpec("MEMENTO_RESEARCH_SAMPLE", 14, "DRAGON_BREATH", "科研样本陈列瓶", "战地科研 · 样本收藏"));
        m.put("MEMENTO_EXPEDITION_HORN", new MementoSpec("MEMENTO_EXPEDITION_HORN", 15, "GOAT_HORN", "联合远征号角", "联合远征 · 哨队收藏"));
        KNOWN_MEMENTOS = Collections.unmodifiableMap(m);
    }

    /**
     * P3-123: only these explicitly registered display collectibles may be emitted as
     * typed-choice material-child keys. Guaranteed chapter mementos stay on their own
     * independent {@code sm-c<ch>} receipt path and are never valid choice rewards.
     */
    public static final Set<String> CHOICE_DISPLAY_MEMENTOS = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(
                    "MEMENTO_POWER_HUB_TROPHY",
                    "MEMENTO_FROST_CORE_TROPHY",
                    "MEMENTO_DAWN_CROWN_TROPHY",
                    "MEMENTO_CAMP_SIGNAL_LAMP",
                    "MEMENTO_GRANARY_BASKET",
                    "MEMENTO_FIELD_MEDIC_CASE",
                    "MEMENTO_FIRST_SIGNAL_RADIO",
                    "MEMENTO_FOUNDRY_ANVIL",
                    "MEMENTO_FIELD_TEAM_BADGE",
                    "MEMENTO_SUPPLY_ROUTE_CHART",
                    "MEMENTO_FACTORY_GEAR",
                    "MEMENTO_NETWORK_NODE",
                    "MEMENTO_FLEET_SPYGLASS",
                    "MEMENTO_GRID_BEACON",
                    "MEMENTO_RESEARCH_SAMPLE",
                    "MEMENTO_EXPEDITION_HORN")));

    /** Fail-closed membership check for extra high-tier display choice keys. */
    public static boolean isChoiceDisplayMementoId(String id) {
        return id != null && CHOICE_DISPLAY_MEMENTOS.contains(id);
    }

    /** Strict lookup requiring exact known mementoId AND matching chapterId (fail-closed on unknown/mismatch). */
    public static Optional<MementoSpec> lookup(String mementoId, int chapterId) {
        if (mementoId == null || mementoId.isBlank()) return Optional.empty();
        MementoSpec spec = KNOWN_MEMENTOS.get(mementoId);
        if (spec == null || spec.expectedChapterId() != chapterId) return Optional.empty();
        return Optional.of(spec);
    }
}
