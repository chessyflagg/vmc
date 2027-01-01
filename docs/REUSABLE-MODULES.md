# 模块索引与复用示例（R01–R10）

现行版本以 [版本与维护状态](RELEASE-FOUNDATION.md) 为准；早期验证记录不等于本轮测试。Paper 26.4.1 / Java 25 / Slimefun Legacy 4.1.86。入口来自维护源码与既有测试，**不代表全部模块已拆成独立可安装插件**。本轮沉淀契约、示例、验证入口；未列为本轮已通过的 Java 测试由构建 lane 报告，不重复测试原有全功能。

## 按任务定位

| 修改内容 | 首选入口 | 最小验证 |
| --- | --- | --- |
| 章节与贡献奖 | R01，progression 奖励策略 | 奖池守恒、互斥、重复领奖 |
| 每日、周常、事件、节日 | R02，rules/ 与活动策略 | 模板、冻结周期、一个实际目标 |
| 区域与公开指南 | R03，regions / guide | 隐藏区域、公开投影、有效地点 |
| 传送、领地及资源世界 | R04/R08，travel 及资源策略 | 非 OP 安全/权限及原地返程 |
| 中文显示、指令、上游兼容 | R05/R09，locale、patches | 图片之外的动态两态、原功能不变 |
| 发布、冷备与恢复 | R06，ops | 单个合成回退或恢复路径 |
| 客户端整合包 | R07，packs | 锁和生成成员；依赖变化才启动客户端 |
| 观察与调优 | R08/R10 | 匿名有效活动及资源变化，不排除最高活跃者 |

[示例目录入口](../examples/README.md) 帮助按改动复用既有工具，而不是复制业务引擎。

## 通用检查入口
从干净仓库根使用 build/build.py，参数 --jdk /path/to/jdk25 --deps /path/to/locked-jars --out /path/to/new-empty-output --verify，输出 progression.jar、tpa-bridge.jar。以最终构建 README 为准。额外测试仅按改动选择。Linux 命令模板（先指定实际路径）：

    export OUT=/path/to/built-output
    export DEPS=/path/to/locked-jars
    export CP="$OUT/progression.jar:$OUT/tpa-bridge.jar:$DEPS/*"
    export FIXTURE_DIR="$(mktemp -d)"
    mkdir -p "$FIXTURE_DIR/classes"
    javac -encoding UTF-8 -cp "$CP" -d "$FIXTURE_DIR/classes" plugins/progression/tests/P4IndustryInternalTest.java
    java -ea -cp "$FIXTURE_DIR/classes:$CP" io.wasteland.progression.P4IndustryInternalTest

下列 Java 测试只列测试文件、main 类及参数；都从独立目录以锁定依赖编译运行，不接触正式账本。部分历史测试需额外 fixture 或依赖测试类，勿补伪生产数据使测试通过。

## R01 贡献、奖励与防重复领取
- **入口**：progression 的 season/UnifiedRewardCatalog、P4WorldRewardPolicy、TypedRewardCoordinator、CompensationLedger、AccountEntitlementLedger、EraRankRewardPlanner、P2AReceiptLedger；EventRewardPool。
- **契约**：稳定 ID、固定有理数积分与资源分配、活动/赛季冻结快照；原生物品、研究、权限由适配层处理。排序和结算的纯逻辑最值得复用，无须重写业务引擎。
- **合成例**：贡献45/35/20，10/20/30门槛下前二30档、第三20档；非参与者获独立普通奖励。10件共享材料由三位同分者分4/3/3，排名同位且总数不变。
- **验证**：plugins/progression/tests/P4WorldRewardPolicyTest.java → io.wasteland.progression.season.P4WorldRewardPolicyTest（无参数，含未来章节、历史修正及守恒）。EventRewardPoolTest.java → io.wasteland.progression.EventRewardPoolTest（无参数）。动账本再跑 TransactionFaultRegressionTest.java → io.wasteland.progression.TransactionFaultRegressionTest "$FIXTURE_DIR" plugins/progression/resources/campaign.tsv。当前 Java 回归以构建 lane 记录为准。
- **禁区**：不能用旧收据/ledger覆盖现在的玩家领取状态，冻结签名不是任意修改的配置。跨服初装用独立空 ledger，迁移须明确门控。

## R02 任务、区域、节日与活动模板
- **入口**：ActivityPolicy、ActivityTracking、ExpansionLedger、EventRewardPool、RegionPlan/RegionLedger、LaterChapterEngine、CampaignLedger、SeasonLedger；rules/rotation、calendar、expeditions、event-rules；区域默认由 progression/resources/regions.yml 提供，实际绑定单独管理。每日配对见 daily-choice.properties 与 fresh/generate_daily_choices.py；活动自主出勤见 Expansion.manualIncidentEnd、DailyChoicePolicy 及 tests/io/wasteland/progression/ActivityAccessCheck.java。
- **契约**：稳定目标 ID/类型/计数、贡献权重、开启/结束/领取期；创建实例后冻结规则。新模板若仅使用既有目标类型无需新引擎；设备、击杀、访问等实际证据不能纯配置伪造。
- **合成例**：4铜/一次报告，两人贡献3/1铜、A报告；16铁共享按87.5/12.5分14/2铁；新周期改权重不改旧周期。过期补偿不发全包、不重复。
- **验证**：EventRewardPoolTest.java → io.wasteland.progression.EventRewardPoolTest，无参数。涉及事件深度新增证据再选 EventUpgradeCandidateTest.java → io.wasteland.progression.EventUpgradeCandidateTest，无参数，不套旧 rollback 给当前账本。区域/公开导出见R03。
- **禁区**：未来周常、冰原/节日、资源世界另立游戏预案；不重置已开放活动。

## R03 游戏规则与网页同源生成
- **入口**：guide/build.py、game_data.py、game_pages.py、p3_pages.py、p4_policy_projection.py、content/*；RegionPublicExporter、NativeQuestViews、HandbookRewardView。
- **契约**：当前 build.py 从匹配的 JAR、规则、授权隔离 ledger 收集投影，不是纯静态页面生成器。PyYAML用于实际规则解析；packs/skins也要校验。技术索引分页、完整列表和预览同由TSV产生。
- **合成例**：模拟区域返回仅公开状态/允许计数，私有目标和身份字段不泄露；更新一个规则奖励，网页与游戏同语义。
- **验证**：RegionConfigAndPublicExportTest.java → io.wasteland.progression.RegionConfigAndPublicExportTest "$FIXTURE_DIR" plugins/progression/resources/regions.yml。仅在准备好的隔离实例根运行 python3 -B guide/build.py（不带 --publish，也会写候选 content/game-data.json/public），链接、锚点、重复ID、科技、包哈希自检。完整实例投影需要授权实例输入；干净 checkout 可用 python guide/build.py --demo 独立运行，但不等同实际实例发布。
- **禁区**：不把真实贡献、私有反馈、身份/原 ledger放Git；网页生成物不手工另改。

## R04 传送权益与领地适配
- **入口**：api/CouponCombatGate、travel/TravelCouponPolicy、NativeTravelCouponService、P4LandClaimProtectionBridge、tp-guard；tpa-bridge 的 TpaCouponCore、TpaCouponDurablePlugin、TpaCouponEntitlementPort。
- **契约**：TPHandler 原生同意和权限、LandClaim、Paper 原生事件、生成区块/安全落点、UUID与 AccountEntitlementService。快速权益桥精确版本/SHA守卫；普通原生TP不被替换。
- **合成例**：有3券，一次成功余额减1；拒绝/断线/战斗/落点不安全不扣；已登记事务重启后拒绝重复结算，领地连采仍需授权。
- **验证**：plugins/tpa-bridge/tests/DurableTpaCouponBridgeTest.java → io.wasteland.tpacoupon.DurableTpaCouponBridgeTest "$FIXTURE_DIR"；另 TravelChunkLoadPolicyTest.java → TravelChunkLoadPolicyTest "$FIXTURE_DIR"。改权限才加一次非OP实际原生事件，不能用纯测试替代。
- **禁区**：上游优先公共API；私有接口漂移时快速模式 fail-closed 而普通传送保持。不得借升级偷偷扩大权限/重置券。

## R05 汉化与窄修补工具链
- **入口**：locale/guide（GuideLocale、CommandHelp、静态词库及SFT overlay）、locale/mechanical（MechanicalLocale、词表）、locale/guide/tinker-display、patches/jeg、patches/xapocalypse、[领地原生界面补丁](../patches/landclaim/README.md)（候选）；完整 Slimefun 词库作为授权外部输入，不在仓库。
- **契约**：Java25及匹配Paper/Slimefun/JEG，物品ID和语言描述分离；JEG精确版本窄修附上游、NOTICE/GPL。旧README“候选未上线”是历史证据，不是现况。
- **合成例**：保留 GOLD_PAN ID，仅换中文；缺材料不动库存，科技机器容器不会误选。
- **验证**：patches/jeg/LogicTest.java，按原测试注释匹配候选JAR及fastutil/error_prone/checker-qual/原依赖，javac -cp "$JEG_CANDIDATE:$JEG_DEPS/*" -d "$FIXTURE_DIR/classes" patches/jeg/LogicTest.java；java -ea -cp "$FIXTURE_DIR/classes:$JEG_CANDIDATE:$JEG_DEPS/*" LogicTest。需实际改动才查 /sfzh中文、英文、ID，正常配方与缺料两条路径。
- **禁区**：不盲放兼容守卫，不修改ID/注册与研究权限；上游已修则移除补丁。词表/第三方源码仅按许可入库。

## R06 发布、备份与验收
- **入口**：docs/MAINTENANCE-SOP.md、docs/BACKUP-MANIFEST.md、ops/backup.py、ops/backup_manifest.py、ops/restic_backup.py、ops/release_flow.py；历史 patch_daily_backup.py 不作新部署入口。
- **契约**：隔离选测、制品SHA、回退兼容、正式通知。历史发布器只是版本参考；私有备份与仓库分离。
- **合成例**：去掉 P4 guide 模块则 preflight拒绝；伪tar没该文件拒绝；合法tar恢复单文件且SHA一致。
- **本轮验证通过**：python3 -B ops/test_backup_manifest.py，候选 daily-backup.py --self-test，正式目录静态必要文件和local import审计。未实际停服/演练整服恢复。
- **禁区**：不自动推服，正式安装需审核，绝不回退旧账本覆盖进度。

## R07 三档客户端整合包
- **入口**：packs/client-packs-v2-lock.json、packs/tools/ResolvePack.java、packs/verify_lock.py、guide/content/start.html。
- **契约**：共用锁、逐层加入、官方CDN、SHA1/SHA512、无第三方JAR捆绑；正式沉浸档默认启用作者默认画质。
- **合成检查**：重复路径/非批准CDN拒绝；按层合计12/25/31项。
- **本轮验证通过**：python3 -B packs/verify_lock.py packs/client-packs-v2-lock.json，31项官方条目静态校验通过；哈希格式、相对路径、下载主机、层计数正确，不下载、不证明图形兼容。历史 Fabric resolver 用匹配JAR classpath 编译ResolvePack.java，再运行 java -cp "$FIXTURE_DIR/classes:$FABRIC_DEPS/*" ResolvePack /path/to/isolated-instance。
- **限制**：归档 build-packs.ps1 仍写“联测候选、默认关闭光影”，不能直接用它覆盖正式v2.2配置。当前 packs/build_packs.py 按轻量v2.1、标准v2.1、沉浸v2.4锁及共用配置重建，最近22个成员内容逐字节验证（封装SHA可能不同）；历史 .ps1 不作当前发布入口。参见 packs/README-REBUILD.md。模组/材质/光影从授权官方渠道取得，禁止捆第三方二进制。

## R08 科技、战斗和资源循环
- **入口**：P4IndustryMilestones、P4IndustryLedger、P4CombatPolicy、CombatLootPolicy/Service、FarmBalancePolicy、SlimefunRewardEligibilityResolver；guide/content/p4-supplement.json。
- **契约**：原生研究、能量网络、货运真实事件、xApocalypse有效击杀、当前奖励目录。先复用证据规则而不是替换科技系统。
- **合成例**：4批真实输入成功，5次拒绝；同物同量货运接受，单边/错误物料拒绝。稀缺资源限定合法目标/掉落，排除刷怪笼/环境伤害。
- **验证**：P4IndustryInternalTest.java → io.wasteland.progression.P4IndustryInternalTest，无参数；改战利品再选 CombatLootPolicyTest.java → io.wasteland.progression.CombatLootPolicyTest "$FIXTURE_DIR"。改原生API才测真实一次非OP机器/击杀证明。
- **禁区**：仅库存变化不得伪造货运；不取消领地保护。完整工厂吞吐及资源世界首次自动重置仍待实际观察；资源世界由既有回程、安全及周期策略维护，见 WORLD-GOVERNANCE.md。

## R09 玩家交互与账户
- **入口**：ChapterHandbook、CampaignMenu、QuestMenu、ActionDashboard、NicknameDirectory、NicknameService、NativeMountRewards、NativeMountRecovery；公共命令说明使用 guide/content/p3-commands.json；locale/guide/commands.json 是独立安装生成快照，不能新增另一份导航表。
- **契约**：原生物品、权限、菜单、UUID、任务奖励服务；昵称≠Mojang/离线登录身份，奖励账本不随显示名改变。
- **合成例**：活动开放可点提交、关闭不显示剩余；Alice/ABC双向查询，重名、保留字和格式注入拒绝。
- **验证**：ActionDashboardActivityUiTest.java → io.wasteland.progression.ActionDashboardActivityUiTest，无参数；NicknameDirectoryTest.java → io.wasteland.progression.NicknameDirectoryTest，无参数（内部合成名字/临时ledger）。改真实UI指令走一次非OP操作。
- **禁区**：不写真实身份映射测试、不因改名重置权限领地；复杂模型/战斗坐骑不混入本维护任务。

## R10 小样本观察与调优
- **入口**：现有D/E私有采集器（非OP实际活跃/研究），固定样本与历史明细留在服务器，不传Git。新工具 tools/activity_summary.py 只统计明确指定的匿名已批准输入，不读取游戏根、不重选原固定样本，不替代当前D/E调研。
- **合成例**：两活跃研究量50/15，零行动挂机不计；保留最高50。无有效样本返回 insufficient_active_sample，用审核的历史替代或继续观察。
- **本轮验证通过**：python3 -B tools/activity_summary.py --self-test；实际匿名文件可提供 --input /path/to/approved-aggregate-input.json --min-hours 0.5 --min-actions 1（门槛仅示例，生产阈值由方案决定）。拒绝身份字段，输出仅总量/中位/最大与资源总数。
- **禁区**：不排除最强活跃者，不计挂机，不输出原始映射；不能把一次小样本直接作为自动难度调整依据。

## 后续顺序
先R01–R07现有边界；有实际跨服需求时先复用文档、模板和合成fixture，再考虑独立API/JAR。R08–R10随玩法/观察迭代完善，不把新策划和现行维护混合。每项只留入口/依赖/示例/验证/禁回退条件，避免重复文档和整套历史验证。
