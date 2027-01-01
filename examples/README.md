# 玩法与维护示例

本目录只保存合成配置与可复用入口，不包含正式服数据。已有工具直接引用，不再复制一套逻辑。

| 场景 | 从这里开始 | 验证与边界 |
| --- | --- | --- |
| 调整章节贡献、任选奖励 | [奖励结算与活动示例](rewards-activities/README.md) | 用真实规划器模拟2人、4人；总池守恒与领奖互斥，冻结不重算 |
| 新增周常、节日 | [活动模板](rewards-activities/templates/) | 保持稳定 ID，配置目标/奖池和权重，再调用现有加载器 |
| 新增区域与复兴后周常 | [区域周常示例](rewards-activities/regional-weeklies/README.md) | 先核验公开地点与 NPC，合并增量配置；不复制已运行区域账本 |
| 中文显示 | [指南汉化构建](../locale/guide/BUILD.md)、[JEG 窄补丁](../patches/jeg/README-zh.md) | 保留物品/动作 ID、占位符；上游硬编码才用针对性补丁 |
| 新档客户端包 | [整合包重建](../packs/README-REBUILD.md) | 只改唯一锁与覆盖模板；第三方二进制不入库 |
| 备份恢复 | [配置样例](../ops/backup-config.example.json)、[操作说明](../docs/BACKUP-MANIFEST.md) | 独立测试目录，验证 SHA 与必要成员，不覆盖已有实例 |
| 发行维护 | [版本与配置](../docs/RELEASE-FOUNDATION.md) | 检查真实版本、生成候选、审核后按现有驱动安装 |

## 一个小改动如何走完

例如新增某个周常委托：复制示例中的目标结构到 rules/rotation.yml，补充同 ID 奖励条目；若需要新增权重或目标类型，检查真实活动策略而不是手工另算收益。执行：

    python ops/config_sources.py --write
    python ops/dev.py check --type rules --type fresh

如果实际新服静态输入有变化，审查后先执行 python fresh/profile_check.py --refresh；已有冻结实例保持原样。涉及新原生事件或权限时再做一次隔离普通玩家路径，文档、模板变更不必每次启动整个游戏。

同理，纯文本汉化优先使用配置、语言键或现有 overlay；若原生 GUI 将英文硬编码在 Java 内，先检查固定版本的真实字节，补丁只翻译显示文字并锁好上游依赖。不要改权限、状态值或回调。完整授权译文等外部资产按对应构建说明准备。

[返回模块索引](../docs/REUSABLE-MODULES.md)
