# R01/R02 可运行复用示例：贡献、冻结活动与领奖账本

这是一套**离线合成演示**，不是插件、生产配置、已批准的未来任务或新增上线功能。它复用当前真实 Java 类上的方法，未复制奖励分配公式、账本业务逻辑，也不启动 Paper。适合新服策划调整和维护者了解边界；无需为了移植先拆重型框架。

## 运行

先按仓库 README 用 Java 25 和锁定依赖构建一次。若已有输出可直接使用，不需要重新构建主插件：

    python3 examples/rewards-activities/run.py --jdk /path/to/jdk25 --deps /path/to/locked-jars --build-output /path/to/previous-build

也可在已取得审查批准的 JAR 情况下，用 --jar /path/to/progression.jar --expected-sha <已审核SHA256> 替代 --build-output。--repo 指定有 build/dependencies.lock.json 的清洁仓库位置；--server-root 可替代 --deps，仅解析锁中的依赖文件路径 + 哈希（只读），不读取服务器 ledger。运行器比较 build-report 和仓库锁、校验主 JAR SHA256，并仅编译 ActivityReuseExample.java。临时类和新合成 ledger 自动清理，不用正式运行目录。Windows 可以将 python3 换成本机的 Python3 路径；JDK建议与构建链一致。

### R01：看见真实分配，而不是重新实现算法

scenarios.properties 为两个可平行对照的示例，使用 A/B/C/D 合成标签和人工 UUID。固定同一活动完成目标10个受管感染者+20份面包，真实已存在活动权重表 weekly.perimeter 为75%击杀/25%捐赠。本示例为教学缩放，奖池100铁锭+7面包，个人保底2火把；**不是当前末世服实际发奖数量**（实际依据已冻结活动实例的规则/目标/奖励）。

| 合成参与人数 | 贡献 | 铁锭共享 | 个人礼包 |
|---|---|---|---|
| 2 | A 60%、B 40% | A60、B40 | 两人均达标 |
| 4 | A41.25%、B35%、C16.25%、D7.5% | A41、B35、C16、D8 | A/B/C各有，D仅共享 |

真实 EventRewardPool/ExpansionLedger 计算因而可验证：固定池铁锭100、面包7，无额外生成；共享贡献积分精确合计100%。若一般小份额导致拿不到任何池内资源，真实代码有独立有限 fallbackBread，不能把这一机制算成固定池。D一杀无捐，未达个人保底，仍有真实共享物资；不把低贡献直接算无贡献。活动自身 EventRewardPool 的10/35旧层级、个人资格与世界章节新版动态档位是不同机制，不能混淆。

独立比较：将**同一合成100分分布**输入 P4WorldRewardPolicy.loadRevision().plan(chapter=4,...)，2个有效参与者门槛12/24/36，4人8/16/24。这里是调用另一真实规划器对照门槛，不是把活动得分计入世界章节。实际世界章节另有政策签名、有效参与最低5分、排名/档位任选、附带奖励与历史纠正；不能直接把此示例奖池当章奖。

示例还调用真实 ledger：
1. 创建冻结周期且写入快照，重复证据 event ID 拒绝；
2. 使用 reserve/resolve 模拟成功捐赠（不操作真实库存）；
3. beginClaim 后冷开 ledger，确认 IN_FLIGHT 持久化；
4. resolve(false) 安全重新领取，resolve(true) 后单次 DONE，第二次申请拒绝；
5. 试以同一 cycle key 修改奖池，被 create 拒绝，原快照与原结算保持。

想换合成输入：在 scenarios.properties 的 scenarios 中增加一个新 ID（小写字母1–12），例如 three，并定义 three=A:3:6,B:4:7,C:3:7；仍须恰好10杀/20捐且每人有实际贡献。固定原 two/four 样本作为预期对照。若改真实活动目标或权重，应重审模板与发布签名，不修改已启动账本。过期补偿的完整既有回归另见 build/tests/ActivityPolicySmoke.java，按同一构建入口的 --verify 执行；此演示不再复跑整个历史套件。

### R02：周常、节日和NPC的正确扩展入口

templates/ 文件都是示例；未复制到生产 rules/，未安排2099节日：

| 文件 | 说明 | 可做到 / 不能做到 |
|---|---|---|
| rotation.yml | 新周常样例 | 真正既有解析器 Expansion.templates 可读；只使用已支持 donate/kill。启用新 ID 前需审批、对应 loop 覆盖层、时代门槛、轮换、保护及非OP实际验证 |
| calendar.yml | 新节日样例 | 既有祭日格式，Asia/Shanghai开始含/结束不含，日期窗>0且≤31天；这里只用 donate/harvest，2099年仅演示 |
| loop-rewards.yml | 与前两份配套覆盖 | 相同 ID 的 pack（个人达保底才有）、bonus-pool（共享）、coupons、display；原有 loader 在开新周期时应用，不在冻结后重算 |
| desired-weights.properties | 欲议权重 | 真实 ActivityPolicy.parse/validate 校验ID精确匹配、正权重合计100；**当前 resource 表不认识新示例ID，freeze返回未加权**。要启用新周常权重需审批并增加已锁资源 entry 后重新构建。节日权重示例只是结构设计，通用节日未内置此 policy entry；元旦有 NewYear2027 专门逻辑，不隐性推广 |
| roam-example.properties | 已有 native merchant 角色 | 使用 NativeRoamingEncounter.roleCycle → ActivityPolicy.freeze，真实已有权重20%见面/80%交付；**NPC角色不从此 .properties 或独立 YAML 注册**，示例只指导使用现有 adapter |

运行器验证前两类模板通过实际 YAML 解析、Cycle 构造的边界和所提议权重的真实校验，证明它们尚未悄悄激活已有权重表。模板样例运行没有调用完整 Expansion.validate（实际插件加载阶段做物品是否有效、库存容量、坐标/目标类型、Slimefun研究项等检查）、也没有发放物品或执行领取/NPC行为。正式合入前仍要用实际隔离插件完成一条真实非OP成功/失败测试。

既有允许玩法：donate（原生材料或精确 sf:ID）、visit（x,y,z,radius，target 1，半径1–40）、kill（managed/frost/managed_local/frost_local）、research（power，target1）、harvest（WHEAT/CARROTS/POTATOES/BEETROOTS，目标≤128）、boat（water_chunks，目标≤24）。npc类型由已有原生角色证据推动，不能仅凭定义目标新增任意角色。merchant、medic、engineer（时代≥1）、explorer（需要另一公共勘察点）四已有角色由代码创建；地点必须为开放且核验过的公共区域，不能使用此示例坐标部署。

跨服复用优先顺序：确认原生平台和实际插件依赖 → 从样例挑现有目标类型/基于实际经济定奖励 → 保留冻结、资格、事务逻辑 → 更换公共地点与领域证据适配 → 用合成+一条原生隔离路径验证；不要复制任何旧玩家 UUID、历史 ledger、世界坐标或秘密。原生NPC注册、全新证据和专属节日特殊玩法超出简单配置模板，需要明确设计与审核。

### 本轮验证（2026-12-29）

在已有 Java25.0.3 环境下复用之前干净构建的脱敏 progression.jar SHA256 a90ce8fa4b99920fbac3f701ab09ae195df724f012c80a0e670cc0a4c66c6a5a，21项依赖锁全部核对成功；运行新示例一次，返回 REWARD_ACTIVITY_REUSE_EXAMPLE_PASS：

- 两种参与人数与权重结算守恒，低贡献共享与个人保底分开；
- 两种场景均冷开 ledger/失败重试/重复领取拒绝，旧快照不可被新池重定价；
- 真实P4 planner 两种人数动态门槛一致；
- 新周常和未来节日的结构、权重匹配校验通过，未被误认为真实已激活；
- 已有 merchant 角色实际冻结两目标 i2_meet/i2_supplies 的20/80权重。

未重建主插件、未运行服务、未改正式服/真实账本，也未做真实物资/NPC发放。验证仅此离线演示，不是新游戏内容验收。

区域复兴后的周常配置示例见 [regional-weeklies](regional-weeklies/README.md)。
