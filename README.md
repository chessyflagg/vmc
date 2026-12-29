# VMC | Volcano 末世服维护源码
本仓库是独立私有维护基线，不是运行中的服务器或冷备。当前对应 2026-12-29 10:40 的 Paper 26.4.1 / Java 25 版。
**禁止直接部署本脱敏基线。** 占位指南域名、NPC 绑定等安全默认值，须由实例管理员重新配置；实际正式制品 SHA 见 release/baseline.json。不得回退旧账本覆盖玩家新进度；不自动部署。
- plugins/progression、tpa-bridge、tp-guard：自有插件源码、资源和合成测试。
- rules：规则模板与任务、活动、奖励参数。
- guide：生成器、文本、规则投影。真正实例的配置、图片与整合包制品由管理员本地提供。
- locale：自定义桥、命令说明。未确认第三方来源的衍生词表留在原私有归档。
- patches/jeg：保留 GPL-3.0-only 上游窄补丁、NOTICE、原许可。
- packs：官方下载锁、SHA；历史脚本仅参考，第三方二进制不入库。
- ops/reference：不执行的脱敏历史运维参考；新实例须重新配置、审查。
- docs/MAINTENANCE-ROADMAP-20261229.md、BASELINE-IMPORT.md、THIRD-PARTY.md：计划、导入边界、授权说明。
- docs/SOURCE-MANIFEST.json：首批导入文件来源、SHA256、变换，后续修改以 Git 历史管理。

## 本地维护入口
统一 Java25 构建和最小回归见 build/README.md；具体测试证据见 docs/BUILD-VALIDATION.md。运维流程见 docs/MAINTENANCE-SOP.md、备份清单见 docs/BACKUP-MANIFEST.md、复用索引见 docs/REUSABLE-MODULES.md。

## 可移植构建与复用样例
- `python3 guide/build.py --demo` 生成离线示范：规则快照、18页、46项个人任务、1917项科技；不访问正式服/反馈，不提供虚假下载。参见 guide/README.md。
- build/OPTIONAL-PLUGINS.md：TPGuard、GuideLocale、MechanicalLocale 的统一可选构建；第三方词典需从授权本地输入提供，缺失拒绝打包。
- examples/rewards-activities/README.md：用真实结算与活动冻结类运行合成贡献分、领奖事务、周常/节日和原生NPC模板。
- docs/IMPLEMENTATION-STATUS.md：持续跟踪维护路线状态和剩余工作。
- packs/README-REBUILD.md：三档客户端包可从锁和共用文本覆盖项离线重建；全部16个包内成员与正式包逐字节相同，沉浸档默认开启光影，不会下载/捆绑第三方二进制。
