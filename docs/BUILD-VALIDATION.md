# 2026-12-29 M02/M03 原始正式快照构建证据

## 结论
原始 2026-12-29 10:40 正式版维护包中的 progression 与 TPA bridge 已从空输出目录重建。未停服，未运行新的 Paper 服务，未改动生产配置/玩家/账本。此结果证明维护源码与此前上线过的 JAR 功能等价（基于逐 entry 比较、唯一差异完整反汇编以及既有正式版加载验证），不是重新真实服务器加载测试，也不代表脱敏版可直接替换生产。

| 项目 | progression | tpa-bridge |
|---|---|---|
| Java 源数（不含测试） | 238 | 4 |
| Class 数 | 1000 | 16 |
| 正式参考 SHA256 | `5d72625c4ecf6f8f281d860135aca154948e6f4c390c5cac574459d716f461a8` | `6f76426da366d9db911d153e78318b0c6f56eadf99b6ee3d29701242bf1c56ac` |
| 本次干净构建 SHA256 | `b7742f2e31d098e31477d28d33c6cd3bf1ccfa2e2678a26cb0930363abb0162d` | `acd1c48b470666a967941c1927e3ca020f8a8bfa635563cc2d84f010e98d5730` |
| ZIP 非目录条目差异 | 无缺少、无多余；仅1个 class 差异 | 所有内容 SHA 完全一致 |
| 例外复核 | `P4WorldRewardPolicy$LegacyAward.class`，完整 `javap -p -v` 显示仅6处 LineNumberTable 从179→189；类长度同为1862 bytes，所有指令、结构、常量等输出相同 | 无 |

JAR 整体 SHA 因封装时间/顺序等差异并不等同正式参考；未宣称 bit-exact。依赖 21 项均匹配先前 lock；遗漏/漂移的旧非必要依赖不带入新入口（旧 JEG 不直接依赖，缺失 Via/annotation 等未被业务源码构建所需）。保留 Paper 真实编译/链接需要的库，不通过新增依赖或下载网络组件来强行通过构建。

## 运行证据
命令：`python3 build/build.py --jdk <JDK25> --deps <locked-jars> --out <new-empty-output> --reference <release-reference-jars> --verify`
JDK：Microsoft OpenJDK 25.0.3+9-LTS，javac 输出 25.0.3。编译提示原有 `CHUNK_GEN` API 已过时，不是新问题。

五项通过：
- EventRewardLedgerTest：27 项，原快照、贡献共享守恒、冷启 pending、失败重试、重复拒绝。
- P4WorldRewardPolicyTest：13 个未来章奖池、历史校正、10 人并列及守恒。
- P4WorldRewardStateTest：原欠权利、两档任选、追赶、冷状态、拒绝重复。
- DurableTpaCouponBridgeTest：21 项真实 entitlement ledger 的纯 Java 集成断言。
- ActivityPolicySmoke：加权冻结、有限补偿、冷启失败后重试、拒绝重复。
上述仅 synthetic I/O，全部使用新输出目录。无真实账户/世界数据。

原 release 2026-12-29 10:40 的运行验证已经覆盖普通 TPA、即时权益 TPA、战斗拒绝、失败补偿、公开路线隔离测试、生产健康状态。此次字节码核对与纯逻辑回归复用其证据，不重复现场操作，不声称新 Paper/真实非OP运行加载；对后续变更（含实例配置脱敏后回填）仍须按风险运行代表性的实际成功/失败路径、网页生成及规则一致性检查。

## 集成后脱敏仓库实测
最终 staged 构建输入 395 项与工作区一致，构建输入清单 SHA256 `05c2672f20a3f34f72c131eff5509b32566549fd434824044bf2be39e8315025`。JDK25.0.3：Progression 238源/1000类，制品 SHA256 `a90ce8fa4b99920fbac3f701ab09ae195df724f012c80a0e670cc0a4c66c6a5a`；TPA bridge 4源/16类，SHA256 `a9e38d564a1e2f42097faf91b9c4e6da0e30371806d8d92fd640c31cee10e392`。五项重点 pure synthetic tests 全通过。

Bridge 内容与正式制品逐条目一致。Progression 无缺失或多余条目，9个变化条目为 config.yml、ActionDashboard、FeedbackCommands、LaterNativeSiteBinder、MenuPolicy及内部AllowedUrl、NativeRoamingEncounter、NoticeFeed、LegacyAward（仅调试行号），符合实例默认值脱敏；没有对正式服作新运行加载或安装。维护标签仅对应此源码基线。
