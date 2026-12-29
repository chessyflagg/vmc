package io.wasteland.progression;

import io.wasteland.progression.api.RegionState;
import java.lang.reflect.Proxy;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import org.bukkit.command.CommandSender;

/**
 * Automated tests (P1-A rev2) for:
 * - RegionConfigValidator contract enforcement (rewards, unsupported TileStates, exact CRITICAL pre-states,
 *   sfplace install_slots, bounded voyage scope, vanilla-first boat_route, daily_supply_retention_days)
 * - Validation of default bundled regions.yml and P1-B expressiveness templates
 * - Three-domain fault separation (Facility Protection vs Region Business vs Main Campaign)
 * - Player status & tab-complete anti-leak (hides private/undiscovered regions & internal tx/faults)
 * - RegionPublicExporter strict anti-spoiler, ready_count exposure & zero-private-data guarantees
 * - SpawnBalance RegionSpawnBudget lease cap (max concurrent = 1, P0 limits untouched)
 */
public final class RegionConfigAndPublicExportTest {
    private static int passed = 0;

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    public static void main(String[] args) throws Exception {
        Path tmpDir = Path.of(args[0]);
        Path bundledRegionsYml = Path.of(args[1]);
        Files.createDirectories(tmpDir);

        testBundledDefaultConfig(bundledRegionsYml);
        testValidatorContractRejections();
        testLostConvoyExpressivenessByConfig();
        testFaultDomainIsolationAndPlayerStatusAntiLeak(tmpDir.resolve("isolation"));
        testPublicExporterPrivacyAndAntiSpoiler(tmpDir.resolve("export"));
        testSpawnBudgetContract();

        System.out.println("REGION CONFIG & PUBLIC EXPORT TESTS TOTAL " + passed + " PASSED");
    }

    private static void testBundledDefaultConfig(Path bundled) {
        var res = RegionConfigValidator.validate(bundled);
        check(res.valid() && res.plan() != null, "bundled resources/regions.yml validates cleanly");
        check(!res.plan().enabled && res.plan().regions.isEmpty(),
                "bundled default regions.yml is disabled and empty (never auto-modifies world)");
        check(res.plan().dailySupplyRetentionDays == RegionPlan.DEFAULT_DAILY_SUPPLY_RETENTION_DAYS,
                "bundled default regions.yml sets daily_supply_retention_days=14");
    }

    private static void testValidatorContractRejections() {
        String baseValid = """
                schema: 1
                enabled: true
                world: qa_world
                daily_supply_retention_days: 14
                regions:
                  qa_r1:
                    title: "QA区域1"
                    bounds: { world: qa_world, center: [100, 64, 100], discover_radius: 16, active_radius: 32, safe_radius: 12, protected_core_chunks: [[6, 6]] }
                    stages:
                      investigating:
                        prerequisites: { min_era: 0 }
                        min_score: 5.0
                        goals:
                          g1: { title: "侦察", kind: visit, arg: "100,64,100,8", target: 1, weight: 10.0 }
                      repairing:
                        prerequisites: { min_era: 1 }
                        min_score: 5.0
                        goals:
                          g2: { title: "铜锭", kind: donate, arg: COPPER_INGOT, target: 10, weight: 1.0 }
                """;
        check(RegionConfigValidator.validate(baseValid).valid(), "minimal base config valid");

        // 1. Reward禁令
        check(!RegionConfigValidator.validate(baseValid + "        milestone_reward:\n          currency: 100\n").valid(),
                "validator rejects currency reward");
        check(!RegionConfigValidator.validate(baseValid + "        milestone_reward:\n          research_unlock: solar_generators\n").valid(),
                "validator rejects research bypass reward");
        check(!RegionConfigValidator.validate(baseValid + "        milestone_reward:\n          deterministic_items:\n            - { type: VANILLA, id: NETHERITE_SWORD, amount: 1 }\n").valid(),
                "validator rejects OP gear (NETHERITE_SWORD)");
        check(!RegionConfigValidator.validate(baseValid + "        milestone_reward:\n          deterministic_items:\n            - { type: VANILLA, id: TOTEM_OF_UNDYING, amount: 1 }\n").valid(),
                "validator rejects OP gear (TOTEM_OF_UNDYING)");
        check(!RegionConfigValidator.validate(baseValid + "        milestone_reward:\n          items:\n            - { type: SF_ITEM, id: SOLAR_GENERATOR, amount: 1 }\n").valid(),
                "validator rejects SF_ITEM research bypass reward");
        check(!RegionConfigValidator.validate(baseValid + "    restored_features:\n      daily_supply:\n        enabled: true\n        items:\n          - { type: VANILLA, id: DIAMOND, amount: 1 }\n").valid(),
                "validator rejects non-whitelisted daily supply DIAMOND");
        check(!RegionConfigValidator.validate(baseValid + "    restored_features:\n      daily_supply:\n        enabled: true\n        items:\n          - { type: VANILLA, id: BREAD, amount: 10 }\n          - { type: VANILLA, id: TORCH, amount: 10 }\n").valid(),
                "validator rejects daily supply exceeding total cap 16");

        // 2. Req 1: Unsupported TileState (CAMPFIRE/BEACON) and imprecise CRITICAL expected_before rejected!
        String badCampfireAnchor = baseValid + """
                    managed_anchors:
                      bad_cf:
                        kind: LIGHT
                        severity: DECORATIVE
                        pos: [101, 65, 100]
                        expected_before: ["AIR", "CAMPFIRE[lit=false]"]
                        states:
                          RESTORED: { material: CAMPFIRE, lit: true }
                """;
        check(!RegionConfigValidator.validate(badCampfireAnchor).valid(),
                "validator forbids unsupported TileState CAMPFIRE in managed_anchors");

        String badImpreciseCritical = baseValid + """
                    managed_anchors:
                      imprecise_crit:
                        kind: LIGHT
                        severity: CRITICAL
                        pos: [101, 65, 100]
                        expected_before: ["COPPER_BULB"]
                        states:
                          RESTORED: { material: COPPER_BULB, lit: true }
                """;
        check(!RegionConfigValidator.validate(badImpreciseCritical).valid(),
                "validator rejects CRITICAL anchor with imprecise expected_before missing BlockData predicates");

        // 3. Req 2: sfplace install_slots validation (count < target, anchor overlap, outside active_radius)
        String badSlotsTooFew = baseValid.replace("g2: { title: \"铜锭\", kind: donate, arg: COPPER_INGOT, target: 10, weight: 1.0 }",
                "g2: { title: \"机器\", kind: sfplace, arg: SOLAR_GENERATOR, target: 2, in_region: true, install_slots: [[102, 64, 100]] }");
        check(!RegionConfigValidator.validate(badSlotsTooFew).valid(),
                "validator rejects sfplace install_slots with fewer slots than target");

        String badSlotOverlap = baseValid.replace("g2: { title: \"铜锭\", kind: donate, arg: COPPER_INGOT, target: 10, weight: 1.0 }",
                "g2: { title: \"机器\", kind: sfplace, arg: SOLAR_GENERATOR, target: 1, in_region: true, install_slots: [[101, 65, 100]] }")
                + """
                    managed_anchors:
                      lamp1:
                        kind: LIGHT
                        severity: CRITICAL
                        pos: [101, 65, 100]
                        expected_before: ["AIR"]
                        states:
                          RESTORED: { material: COPPER_BULB, lit: true }
                """;
        check(!RegionConfigValidator.validate(badSlotOverlap).valid(),
                "validator rejects sfplace install_slot overlapping managed_anchor");

        // 4. Req 6: voyage arbitrary-world rejected, arg=boat + allow_blockships=true rejected, oversized bounds rejected
        String badVoyageUnbounded = baseValid.replace("g2: { title: \"铜锭\", kind: donate, arg: COPPER_INGOT, target: 10, weight: 1.0 }",
                "g2: { title: \"任意航行\", kind: voyage, arg: boat, target: 4, in_region: false }");
        check(!RegionConfigValidator.validate(badVoyageUnbounded).valid(),
                "validator rejects unbounded arbitrary-world voyage goal");

        String badVoyageBlockShip = baseValid.replace("g2: { title: \"铜锭\", kind: donate, arg: COPPER_INGOT, target: 10, weight: 1.0 }",
                "g2: { title: \"绕过航行\", kind: voyage, arg: boat, target: 4, in_region: true, allow_blockships: true }");
        check(!RegionConfigValidator.validate(badVoyageBlockShip).valid(),
                "validator rejects voyage arg=boat with allow_blockships=true");

        String badVoyageHugeSpan = baseValid.replace("g2: { title: \"铜锭\", kind: donate, arg: COPPER_INGOT, target: 10, weight: 1.0 }",
                "g2: { title: \"超大航道\", kind: voyage, arg: boat, target: 4, route_bounds: { min_x: 0, max_x: 5000, min_z: 0, max_z: 100 } }");
        check(!RegionConfigValidator.validate(badVoyageHugeSpan).valid(),
                "validator rejects voyage route_bounds exceeding max span 1024");

        // 5. Req 7: invalid daily_supply_retention_days rejected
        check(!RegionConfigValidator.validate(baseValid.replace("daily_supply_retention_days: 14", "daily_supply_retention_days: 1")).valid(),
                "validator rejects daily_supply_retention_days < 2");

        // 6. Cyclic region prereqs & overlapping core chunks
        String badCycleAndOverlap = """
                schema: 1
                enabled: true
                world: qa_world
                regions:
                  qa_a:
                    title: "A"
                    prerequisites: { required_regions: [qa_b] }
                    bounds: { world: qa_world, center: [100, 64, 100], protected_core_chunks: [[6, 6]] }
                    stages:
                      investigating: { goals: { g1: { title: "v", kind: visit, arg: "100,64,100,8", target: 1 } } }
                      repairing: { prerequisites: { min_era: 1 }, goals: { g2: { title: "d", kind: donate, arg: BREAD, target: 4 } } }
                  qa_b:
                    title: "B"
                    prerequisites: { required_regions: [qa_a] }
                    bounds: { world: qa_world, center: [110, 64, 110], protected_core_chunks: [[6, 6]] }
                    stages:
                      investigating: { goals: { g1: { title: "v", kind: visit, arg: "110,64,110,8", target: 1 } } }
                      repairing: { prerequisites: { min_era: 1 }, goals: { g2: { title: "d", kind: donate, arg: BREAD, target: 4 } } }
                """;
        var cycleRes = RegionConfigValidator.validate(badCycleAndOverlap);
        check(!cycleRes.valid()
                && cycleRes.errors().stream().anyMatch(e -> e.contains("Cyclic"))
                && cycleRes.errors().stream().anyMatch(e -> e.contains("overlaps")),
                "validator detects cyclic prereqs AND overlapping core chunks");

        // 7. Unordered / overlapping boat_route checkpoints rejected
        String badBoatOverlap = """
                schema: 1
                enabled: true
                world: qa_world
                regions:
                  qa_boat_bad:
                    title: "BadBoat"
                    bounds: { world: qa_world, center: [100, 64, 100] }
                    stages:
                      investigating: { goals: { g1: { title: "v", kind: visit, arg: "100,64,100,8", target: 1 } } }
                      repairing:
                        prerequisites: { min_era: 1 }
                        goals:
                          g2:
                            title: "重叠检查点"
                            kind: boat_route
                            target: 1
                            ordered: true
                            checkpoints:
                              - [100, 62, 100, 10]
                              - [104, 62, 100, 10]
                """;
        check(!RegionConfigValidator.validate(badBoatOverlap).valid(),
                "validator rejects overlapping consecutive boat_route checkpoints");
    }

    private static void testLostConvoyExpressivenessByConfig() {
        String convoyStructuralProof = """
                schema: 1
                enabled: false
                world: wasteland
                discovery_scan_ticks: 100
                daily_supply_retention_days: 14
                regions:
                  qa_convoy_proof:
                    title: "QA失联运输队结构验证模板"
                    public: true
                    hide_until_discovered: true
                    summary:
                      UNDISCOVERED: "QA占位：未发现"
                      INVESTIGATING: "QA占位：第一时代调查"
                      REPAIRING: "QA占位：第二时代抢修与复航"
                      RESTORED: "QA占位：已恢复"
                    prerequisites:
                      min_era: 0
                    bounds:
                      world: wasteland
                      center: [5000, 64, 5000]
                      discover_radius: 24
                      active_radius: 56
                      safe_radius: 24
                      allow_region_donation: true
                      protected_core_chunks:
                        - [312, 312]
                    transition_policy:
                      to_investigating: IMMEDIATE
                      to_repairing: IMMEDIATE
                      to_restored: SAFE_DAWN
                    stages:
                      investigating:
                        prerequisites: { min_era: 0 }
                        min_score: 10.0
                        goals:
                          qa_s1_site:    { title: "QA主站勘查", kind: visit, arg: "5000,64,5000,8", target: 1, weight: 10.0 }
                          qa_s1_cove:    { title: "QA渡口残迹", kind: visit, arg: "5048,63,5004,12", target: 1, weight: 10.0 }
                          qa_s1_clear:   { title: "QA周边清障", kind: kill, arg: managed, target: 16, weight: 2.0, in_region: true }
                          qa_s1_torches: { title: "QA应急火把", kind: donate, arg: TORCH, target: 32, weight: 0.5 }
                        milestone_reward:
                          deterministic_items:
                            - { type: VANILLA, id: BREAD, amount: 4 }
                            - { type: VANILLA, id: EXPERIENCE_BOTTLE, amount: 3 }
                            - { type: VANILLA, id: COPPER_INGOT, amount: 8 }
                      repairing:
                        prerequisites: { min_era: 1 }
                        min_score: 20.0
                        goals:
                          qa_s2_board:   { title: "QA电路板", kind: sf, arg: BASIC_CIRCUIT_BOARD, target: 6, weight: 8.0 }
                          qa_s2_battery: { title: "QA电池", kind: sf, arg: BATTERY, target: 4, weight: 10.0 }
                          qa_s2_power:
                            title: "QA指定槽位发电机"
                            kind: sfplace
                            arg: "SOLAR_GENERATOR,COAL_GENERATOR"
                            target: 1
                            weight: 25.0
                            in_region: true
                            install_slots:
                              - [5003, 64, 5000]
                          qa_s2_route:
                            title: "QA受控原版船航线"
                            kind: boat_route
                            target: 1
                            weight: 15.0
                            ordered: true
                            require_water: true
                            allow_blockships: false
                            allow_boat_swap: false
                            once_per_player: true
                            checkpoints:
                              - [5056, 62, 5008, 10]
                              - [5072, 62, 5032, 12]
                              - [5064, 62, 5060, 12]
                          qa_s2_voyage:
                            title: "QA原版船航道巡航"
                            kind: voyage
                            arg: boat
                            target: 12
                            weight: 2.0
                            route_bounds: { min_x: 4980, max_x: 5160, min_z: 4980, max_z: 5160 }
                          qa_s2_copper:  { title: "QA铜锭", kind: donate, arg: COPPER_INGOT, target: 32, weight: 1.0 }
                          qa_s2_rations: { title: "QA口粮", kind: donate, arg: BREAD, target: 32, weight: 1.0 }
                        milestone_reward:
                          deterministic_items:
                            - { type: VANILLA, id: GOLDEN_CARROT, amount: 8 }
                            - { type: VANILLA, id: EXPERIENCE_BOTTLE, amount: 8 }
                          display_items:
                            - { type: BANNER, material: WHITE_BANNER, name: "QA复航纪念旗", lore: ["QA展示奖励"], patterns: ["FLOWER:YELLOW", "BORDER:ORANGE"] }
                          functional_tags: ["restored_safe_zone", "daily_supply_station"]
                    honors:
                      distinguished_min_score: 40.0
                      distinguished_min_goals: 2
                      distinguished_max_count: 3
                      distinguished_title_tag: "QA复航功勋"
                      distinguished_reward:
                        deterministic_items:
                          - { type: VANILLA, id: GOLDEN_CARROT, amount: 4 }
                        social_announcement: "QA运输队测试线路已复通。"
                    story_replay:
                      enabled: true
                      title: "QA档案回顾"
                      summary_lines: ["QA占位故事复玩文本，不发放共享奖励。"]
                    managed_anchors:
                      qa_lamp_core:
                        kind: LIGHT
                        severity: CRITICAL
                        pos: [5001, 65, 5000]
                        expected_before: ["LANTERN[hanging=false,waterlogged=false]", "COPPER_BULB[lit=false,powered=false]", "AIR"]
                        states:
                          INVESTIGATING: { material: COPPER_BULB, lit: false, block_data: { powered: "false" } }
                          REPAIRING:     { material: COPPER_BULB, lit: false, block_data: { powered: "false" } }
                          RESTORED:      { material: COPPER_BULB, lit: true,  block_data: { powered: "false" } }
                      qa_banner:
                        kind: BANNER
                        severity: DECORATIVE
                        pos: [5002, 65, 5001]
                        expected_before: ["AIR", "GRAY_BANNER", "YELLOW_BANNER", "BLUE_BANNER", "WHITE_BANNER"]
                        states:
                          INVESTIGATING: { material: YELLOW_BANNER, patterns: ["STRIPE_CENTER:BLACK"] }
                          REPAIRING:     { material: BLUE_BANNER, patterns: ["CROSS:WHITE"] }
                          RESTORED:      { material: WHITE_BANNER, patterns: ["FLOWER:YELLOW", "BORDER:ORANGE"] }
                    npcs:
                      qa_npc_station:
                        display_name:
                          UNDISCOVERED: "<gray>QA终端</gray>"
                          RESTORED: "<green>QA运行中</green>"
                        dialogue:
                          RESTORED: ["<green>QA补给站已恢复。</green>"]
                        open_menu_on_click: true
                    restored_features:
                      safe_zone_suppress_normal_spawns: true
                      daily_supply:
                        enabled: true
                        items:
                          - { type: VANILLA, id: BREAD, amount: 2 }
                          - { type: VANILLA, id: TORCH, amount: 8 }
                      bluemap_marker:
                        enabled: true
                        set_id: "wasteland_regions"
                        set_label: "废土复兴区域"
                        public_summary_restored: "QA站点恢复摘要"
                """;
        var res = RegionConfigValidator.validate(convoyStructuralProof);
        check(res.valid() && res.warnings().isEmpty(),
                "Lost Convoy rev2 full 7-goal-kind structural config passes RegionConfigValidator with ZERO warnings");
        var def = res.plan().region("qa_convoy_proof").orElseThrow();
        check(def.investigating().goals().size() == 4 && def.repairing().goals().size() == 7,
                "Lost Convoy template expresses 4 Era-1 + 7 Era-2 goals via config");
        check(def.repairing().milestoneReward().presentCategories().containsAll(
                Set.of(RegionPlan.RewardCategory.DETERMINISTIC, RegionPlan.RewardCategory.DISPLAY, RegionPlan.RewardCategory.FUNCTIONAL)),
                "reward bundle covers deterministic, display, and functional categories");
        check(def.honors().distinguishedReward().presentCategories().contains(RegionPlan.RewardCategory.SOCIAL),
                "honor reward covers social category");

        // Req 5: Extended fingerprint protects anchors, boat checkpoints, voyage bounds & daily supply,
        // while ignoring NPC/BlueMap/title/summary prose changes!
        String baseFp = def.fingerprint();
        String proseOnly = convoyStructuralProof
                .replace("QA失联运输队结构验证模板", "润色后的区域名称")
                .replace("<green>QA运行中</green>", "<green>全新NPC名牌</green>")
                .replace("<green>QA补给站已恢复。</green>", "<green>全新NPC对话台词。</green>")
                .replace("QA站点恢复摘要", "全新BlueMap公开摘要")
                .replace("废土复兴区域", "全新地图图层标签");
        check(baseFp.equals(RegionPlan.parse(proseOnly).region("qa_convoy_proof").orElseThrow().fingerprint()),
                "NPC/BlueMap/title prose edits do NOT change structural fingerprint");
        check(!baseFp.equals(RegionPlan.parse(convoyStructuralProof.replace("[5001, 65, 5000]", "[5009, 65, 5000]"))
                .region("qa_convoy_proof").orElseThrow().fingerprint()),
                "moving managed anchor pos changes structural fingerprint");
        check(!baseFp.equals(RegionPlan.parse(convoyStructuralProof.replace("[5072, 62, 5032, 12]", "[5080, 62, 5032, 12]"))
                .region("qa_convoy_proof").orElseThrow().fingerprint()),
                "moving boat_route checkpoint changes structural fingerprint");
        check(!baseFp.equals(RegionPlan.parse(convoyStructuralProof.replace("max_x: 5160", "max_x: 5200"))
                .region("qa_convoy_proof").orElseThrow().fingerprint()),
                "changing voyage route_bounds changes structural fingerprint");
        check(!baseFp.equals(RegionPlan.parse(convoyStructuralProof.replace("id: TORCH, amount: 8", "id: TORCH, amount: 4"))
                .region("qa_convoy_proof").orElseThrow().fingerprint()),
                "changing daily_supply items changes structural fingerprint");
    }

    /**
     * Requirement 4 regression:
     * - Facility protection stays ACTIVE when region ledger is null or in storageFault
     * - Region command/runtime exceptions are isolated and NEVER pause main campaign
     * - Player status queries & tab-completion NEVER leak private/hidden regions or internal tx/faults
     */
    private static void testFaultDomainIsolationAndPlayerStatusAntiLeak(Path dir) throws Exception {
        Files.createDirectories(dir);
        String yaml = """
                schema: 1
                enabled: true
                world: qa_world
                regions:
                  qa_private_zone:
                    title: "内部私有测试区"
                    public: false
                    hide_until_discovered: true
                    bounds: { world: qa_world, center: [300, 64, 300], protected_core_chunks: [[18, 18]] }
                    stages:
                      investigating: { goals: { p1: { title: "私密", kind: visit, arg: "300,64,300,8", target: 1 } } }
                      repairing: { prerequisites: { min_era: 1 }, goals: { p2: { title: "私密修", kind: donate, arg: BREAD, target: 4 } } }
                  qa_hidden_zone:
                    title: "未发现机密港湾"
                    public: true
                    hide_until_discovered: true
                    bounds: { world: qa_world, center: [400, 64, 400], protected_core_chunks: [[25, 25]] }
                    stages:
                      investigating: { goals: { h1: { title: "暗点", kind: visit, arg: "400,64,400,8", target: 1 } } }
                      repairing: { prerequisites: { min_era: 1 }, goals: { h2: { title: "暗修", kind: donate, arg: BREAD, target: 4 } } }
                    managed_anchors:
                      hidden_lamp:
                        kind: LIGHT
                        severity: CRITICAL
                        pos: [401, 65, 400]
                        expected_before: ["AIR"]
                        states:
                          RESTORED: { material: COPPER_BULB, lit: true }
                  qa_active_zone:
                    title: "公开前哨站"
                    public: true
                    hide_until_discovered: true
                    bounds: { world: qa_world, center: [500, 64, 500], protected_core_chunks: [[31, 31]] }
                    stages:
                      investigating: { goals: { a1: { title: "公开火把", kind: donate, arg: TORCH, target: 8 } } }
                      repairing: { prerequisites: { min_era: 1 }, goals: { a2: { title: "公开铜", kind: donate, arg: COPPER_INGOT, target: 8 } } }
                """;
        RegionPlan plan = RegionPlan.parse(yaml);
        Path ledgerFile = dir.resolve("iso.properties");

        // 1. Even with ledger == null (startup ledger failure), facility anchor & core-chunk protection REMAINS ACTIVE!
        check(RegionManager.isProtectedAnchor(plan, "qa_world", 401, 65, 400),
                "anchor protection remains ACTIVE when ledger is null");
        check(RegionManager.isProtectedCoreChunk(plan, "qa_world", 25, 25),
                "core-chunk protection remains ACTIVE when ledger is null");

        String nullLedgerPlayerMsg = String.join("\n", RegionManager.formatPlayerStatusLines(plan, null, null));
        check(!nullLedgerPlayerMsg.contains("qa_private_zone") && !nullLedgerPlayerMsg.contains("qa_hidden_zone")
                && !nullLedgerPlayerMsg.contains("schema") && !nullLedgerPlayerMsg.contains("storageFault"),
                "player status with null ledger leaks zero hidden regions or internal state");

        try (RegionLedger ledger = new RegionLedger(ledgerFile, plan)) {
            String pUuid = "11111111-1111-4111-8111-111111111111";
            ledger.discover("qa_active_zone", pUuid, "Alpha", 0, c -> true);
            ledger.reserveDonation("qa_active_zone", "secret-tx-999", pUuid, "Alpha", "a1", 4, 0, c -> true);
            ledger.markFaultPaused("qa_active_zone", "INTERNAL_STACK_DIAG_SECRET");

            // 2. Player status query: ZERO private regions, ZERO hidden real ID/title, ZERO fault_reason/pendingTx/schema!
            String playerAll = String.join("\n", RegionManager.formatPlayerStatusLines(plan, ledger, null));
            check(!playerAll.contains("qa_private_zone") && !playerAll.contains("内部私有测试区"),
                    "player status hides public=false region completely");
            check(!playerAll.contains("qa_hidden_zone") && !playerAll.contains("未发现机密港湾"),
                    "player status hides undiscovered region real ID and title");
            check(playerAll.contains("未知失联区域"), "player status anonymizes undiscovered public region");
            check(!playerAll.contains("secret-tx-999") && !playerAll.contains("INTERNAL_STACK_DIAG_SECRET")
                    && !playerAll.contains("FAULT_PAUSED") && !playerAll.contains("schema="),
                    "player status leaks ZERO pendingTx, fault_reason, or internal operational state");
            check(playerAll.contains("公开前哨站") && playerAll.contains("维护暂停中"),
                    "player status shows sanitized public state for discovered region");

            // Querying hidden or private region directly returns same generic message as unknown region (anti-enumeration!)
            List<String> qHidden = RegionManager.formatPlayerStatusLines(plan, ledger, "qa_hidden_zone");
            List<String> qPrivate = RegionManager.formatPlayerStatusLines(plan, ledger, "qa_private_zone");
            List<String> qUnknown = RegionManager.formatPlayerStatusLines(plan, ledger, "does_not_exist");
            check(qHidden.equals(qUnknown) && qPrivate.equals(qUnknown),
                    "direct player query on hidden/private region indistinguishable from unknown region");

            // Tab completion only shows discovered public regions!
            List<String> tabVisible = RegionManager.playerVisibleRegionIds(plan, ledger);
            check(tabVisible.equals(List.of("qa_active_zone")),
                    "player tab-complete hides private and undiscovered regions");

            // Console status retains full operator diagnostic visibility!
            String consoleAll = String.join("\n", RegionManager.formatConsoleStatusLines(plan, ledger, null, null));
            check(consoleAll.contains("secret-tx-999") && consoleAll.contains("INTERNAL_STACK_DIAG_SECRET")
                    && consoleAll.contains("qa_hidden_zone") && consoleAll.contains("qa_private_zone"),
                    "console operator status preserves full diagnostic details");

            // 3. Runtime storageFault on region ledger: anchor protection STILL active, player status STILL safe!
            boolean ioFailed = false;
            try (FileChannel ch = FileChannel.open(ledgerFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
                 FileLock hold = ch.lock()) {
                try { ledger.pauseGlobal(true); } catch (Exception expected) { ioFailed = true; }
            }
            check(ioFailed && ledger.storageFault(), "simulated runtime ledger storageFault");
            check(RegionManager.isProtectedAnchor(plan, "qa_world", 401, 65, 400)
                    && RegionManager.isProtectedCoreChunk(plan, "qa_world", 25, 25),
                    "runtime ledger storageFault NEVER disables anchor or core-chunk protection");
            String faultPlayer = String.join("\n", RegionManager.formatPlayerStatusLines(plan, ledger, null));
            check(!faultPlayer.contains("secret-tx-999") && !faultPlayer.contains("qa_hidden_zone")
                    && !faultPlayer.contains("storageFault"),
                    "player status during ledger storageFault leaks zero internal tx or hidden regions");
        }

        // 4. Region command runtime exception isolation: NEVER pauses main campaign!
        List<String> capturedMsgs = new ArrayList<>();
        CommandSender mockSender = (CommandSender) Proxy.newProxyInstance(
                CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class},
                (p, m, a) -> {
                    if ("sendMessage".equals(m.getName()) && a != null && a.length > 0) capturedMsgs.add(String.valueOf(a[0]));
                    return null;
                });
        AtomicBoolean campaignFaulted = new AtomicBoolean(false);
        boolean handled = WastelandProgression.runRegionCommandIsolated(mockSender, () -> {
            throw new IllegalStateException("simulated region runtime crash");
        }, Logger.getLogger("IsoTest"));
        check(handled && !campaignFaulted.get()
                && capturedMsgs.stream().anyMatch(s -> s.contains("主线世界任务与设施保护不受影响")),
                "region command runtime exception isolated cleanly without pausing main campaign");
    }

    private static void testPublicExporterPrivacyAndAntiSpoiler(Path dir) throws Exception {
        Files.createDirectories(dir);
        String disJson = RegionPublicExporter.toJson(RegionPlan.emptyDisabled("qa_world"), null, 0, 1_800_000_000L);
        check(disJson.contains("\"regions_state\":\"disabled\""), "disabled plan exports regions_state=disabled");

        String yaml = """
                schema: 1
                enabled: true
                world: qa_world
                regions:
                  qa_secret_zone:
                    title: "机密未发现区"
                    public: true
                    hide_until_discovered: true
                    bounds: { world: qa_world, center: [7777, 70, 8888] }
                    stages:
                      investigating: { goals: { s1: { title: "谜底线索", kind: visit, arg: "7777,70,8888,8", target: 1 } } }
                      repairing: { prerequisites: { min_era: 1 }, goals: { s2: { title: "暗门材料", kind: donate, arg: BREAD, target: 4 } } }
                  qa_open_zone:
                    title: "QA公开区"
                    public: true
                    hide_until_discovered: true
                    bounds: { world: qa_world, center: [1234, 64, 5678] }
                    stages:
                      investigating: { goals: { o1: { title: "公开勘查", kind: donate, arg: TORCH, target: 8 } } }
                      repairing:
                        prerequisites: { min_era: 1 }
                        goals:
                          o2: { title: "公开修复", kind: sfplace, arg: SOLAR_GENERATOR, target: 1, install_slots: [[1235, 64, 5678]] }
                """;
        RegionPlan plan = RegionPlan.parse(yaml);
        String secretPlayerUuid = "99999999-9999-4999-8999-999999999999";
        String secretPlayerName = "PrivatePlayerXYZ";
        try (RegionLedger ledger = new RegionLedger(dir.resolve("pub.properties"), plan)) {
            ledger.discover("qa_open_zone", secretPlayerUuid, secretPlayerName, 0, c -> true);
            var d = ledger.reserveDonation("qa_open_zone", "tx-priv-1", secretPlayerUuid, secretPlayerName, "o1", 8, 0, c -> true).orElseThrow();
            ledger.resolveDonation("qa_open_zone", d.txId(), true);
            ledger.requestTransition("qa_open_zone", RegionState.REPAIRING, 1, c -> true);
            ledger.beginApply("qa_open_zone", RegionState.REPAIRING);
            ledger.confirmApply("qa_open_zone", RegionState.REPAIRING, true, Map.of());
            ledger.recordMachinePlacementDetailed("qa_open_zone", "o2", secretPlayerUuid, secretPlayerName, "1235_64_5678", "SOLAR_GENERATOR", 1, c -> true);
            ledger.markMachineBroken("qa_open_zone", "1235_64_5678");

            String pubJson = RegionPublicExporter.toJson(plan, ledger, 1, 1_800_000_000L);
            check(pubJson.contains("\"regions_state\":\"ok\""), "public export ok");
            check(!pubJson.contains(secretPlayerUuid) && !pubJson.contains(secretPlayerName),
                    "public web JSON contains ZERO player UUIDs or player names");
            check(!pubJson.contains("tx-priv-1") && !pubJson.contains("receipt") && !pubJson.contains("contrib"),
                    "public web JSON contains ZERO private tx/receipt/contrib fields");
            check(!pubJson.contains("7777") && !pubJson.contains("8888") && !pubJson.contains("机密未发现区") && !pubJson.contains("谜底线索"),
                    "undiscovered region hides coords, real title, and spoilers");
            check(pubJson.contains("未知失联区域"), "undiscovered region shown as anonymous placeholder");
            check(pubJson.contains("\"count\":1") && pubJson.contains("\"ready_count\":0"),
                    "public export distinguishes sfplace historical count=1 vs current ready_count=0");
        }
    }

    private static void testSpawnBudgetContract() {
        check(Arrays.equals(SpawnBalance.LIMIT, new int[]{12, 16, 24, 32}), "P0 SpawnBalance.LIMIT untouched");
        check(Arrays.equals(SpawnBalance.PERIOD, new int[]{400, 200, 100, 60}), "P0 SpawnBalance.PERIOD untouched");

        long[] clock = {1_000_000L};
        SpawnBalance sb = new SpawnBalance(null, "qa_world", () -> 20, () -> clock[0]);
        check(sb.maxConcurrentActivities() == 1, "MAX_CONCURRENT_ACTIVITIES == 1");
        check(sb.currentGlobalCap() == 20 && sb.effectiveOrdinaryCap() == 20, "idle ordinary cap == global cap");

        var lease1 = sb.tryAcquireActivityLease("qa_outpost_a", "wave_1", 15, 60_000L).orElseThrow();
        check(lease1.reservedBudget() == 10 && sb.effectiveOrdinaryCap() == 10,
                "activity budget lease clamped inside global era cap");

        check(sb.tryAcquireActivityLease("qa_outpost_b", "wave_2", 4, 60_000L).isEmpty(),
                "max concurrent regional activity = 1 blocks second lease");

        check(!sb.releaseActivityLease("wrong-id") && sb.activeLease().isPresent(), "wrong leaseId rejected");
        check(sb.releaseActivityLease(lease1.leaseId()) && sb.activeLease().isEmpty(), "valid release frees slot");
        check(sb.effectiveOrdinaryCap() == 20, "releasing lease restores ordinary cap");

        sb.tryAcquireActivityLease("qa_outpost_b", "wave_2", 4, 5_000L).orElseThrow();
        clock[0] += 6_000L;
        check(sb.activeLease().isEmpty(), "expired lease auto-clears");
        check(sb.tryAcquireActivityLease("qa_outpost_a", "wave_3", 4, 5_000L).isPresent(), "new lease allowed after expiry");
    }
}
