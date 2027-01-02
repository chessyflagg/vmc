# 版本、配置与维护入口

[项目首页](../README.md) · [发布与更新](DEPLOY.md) · [开发环境](../dev/README.md)

## 当前发行状态

本页是维护者的当前状态入口；下面的版本数据不在其他文档中重复维护。

[release/current.json](../release/current.json) 记录最近已实际发布的版本：源码提交、正式 JAR 名称与 SHA-256、已发布任务静态配置和验收范围。它不是构建输出，也不是正在游玩的账号、世界或领取账本。新候选使用原有 candidate-manifest.json；只在正式验收成功后更新 current.json，不把候选冒充上线版本。

    python ops/release_inventory.py --check-lock
    python ops/release_inventory.py --instance-root /path/to/authorized-server

前者检查已上线清单和当前依赖锁是否一致（若开发分支正在准备下个版本，二者可以有明确差异）；后者仅只读核对真实实例，不启动服务、读取玩家账本或下载依赖。开发锁保留官方 Maven 文件名，正式实例可能使用不同大小写的别名，仍要求准确 SHA。两个自研传送制品的 SHA 更新为已观察到的发布字节；TPGuard 与已发布候选一致，TPA 实例包含后来加入的昵称/接收提示类，源码已有对应实现。尚未声称用当前源码重建后二进制逐项相同。

后续实际发布成功、更新审核后的依赖锁后，可从新通用流程的 complete 回执生成新的发行记录：

    python ops/release_inventory.py --instance-root /path/to/server --receipt /path/to/phase.json --out /path/to/new-release.json

输出需人工复核并补充本次验收与兼容说明，再更新 current.json；不修改正式服。

### 当前仍待观察

- 真人玩家：每日自选路线与领奖、活动自主出勤、首次工业物流、实际队友地图显示。TPA 视角反馈按用户决定结案，未新增真人实测证据。
- 资源世界：首次自动重置及重置后返程。
- 备份：本地已核验；B2 仅完成额度内代表性恢复，不代表整服可直接启动。
- 本地发行适配：通用流程已实际用于空服发布；空投插件停服可能重排 YAML 字段，只对经审核的该单项允许完整解析值等价，其他文件仍须逐字节校验。

[历史实施记录](IMPLEMENTATION-STATUS.md) 保存各批验收证据和限制；[模块索引](REUSABLE-MODULES.md) 对应修改入口与复用方法。[部署](../fresh/README.md)、[开发](../dev/README.md)、[独立备份](BACKUP-MANIFEST.md) 分别服务不同场景。

## 配置归属

| 层 | 唯一编辑入口 | 规则 |
| --- | --- | --- |
| 公共默认玩法 | rules/ 中的章节、事件、节日、周常、远征、奖池 | 生成同名插件内置资源；网页从实例规则读取 |
| 奖励及工业投影 | plugins/progression/resources/ 对应 JSON | 生成 guide/content/ 同名文件；避免两边手改 |
| 新服配置 | fresh/profile.json 指向的 52 项静态输入 | 明确审核后更新清单哈希；不导入生产状态 |
| 实例专属 | 区域坐标/NPC、可选区域周常、实例开关及私有环境 | 单独部署；默认内置 regions.yml 停用且为空。区域周常示例不自动装入新服 |
| 冻结运行状态 | 章节、活动周期、贡献及领取账本、资源世界身份/周期 | 保留既有读写、不可按默认模板覆盖或用历史账本回退 |

修改默认值后，在仓库根执行：

    python ops/config_sources.py --write
    python ops/config_sources.py
    python fresh/profile_check.py

若本次确有新服静态源变化，审核差异后执行 python fresh/profile_check.py --refresh。
11组重复资源有明确单向来源；新增同名重复文件须先声明归属。节日默认模板已与发行规则一致；这是候选源码补齐，不修改现有正式元旦活动冻结记录。实例的三个区域周常及其坐标绑定保持独立。CI 通过 rules 检查约束，不要求为了对齐而复制真实坐标或玩家信息。

## 通用发布流程

原入口 ops/maintain.py 继续承担同步、构建、候选清单、预检和交互批准；没有默认自动安装。新 ops/release_flow.py 供**已审核的本地发布 driver**调用，不提供直接执行正式发布的 CLI，也不读取 GitHub PR 后自动执行。

负责以下共用步骤：

1. 验证版本、明确实例、候选哈希及被授权替换的静态文件；检查空服、控制台和维护锁。
2. 倒计时通知后重新检查，若玩家加入则取消且不重启。
3. 保存受影响的静态回退文件，停服后使用既有冷备工具并验证 SHA。
4. 原子替换经过核准的静态文件、启动并检查健康和版本特有不变量。
5. 仅在新旧读取器兼容且 driver 证明没有新玩家进度时允许静态回退；禁止覆盖账本或世界。网页发布失败不再次重启游戏。
6. 记录 waiting / needs_review / rolled_back / postrelease_review / complete，按审核策略收尾。

本地 driver 保留的少量差异：实例身份及锁位置、批准变更表（相对路径、源、旧/新 SHA）、精确源码 commit、具体插件启动标记、旧/新健康检查、冻结数据兼容证明及网页发布/公告。LocalServer 适配既有 tmux、start.sh、stop.sh、backup.py 和 guide/notice.py；发布时必须使用该实例现有备份和 Restic 锁，不能设一套新锁。未确认读取器兼容时 rollback_compatible 默认关闭。支持按实例复用既有备份轮换，但本模块默认不删除历史备份。

    python ops/test_release_flow.py

合成测试只在临时目录运行，不连接服务端；正式使用仍需获准的空服发布，并按当批版本检验一次代表性路径。旧版本专用脚本作为历史证据，不重复调用。更改真实文件或创建新账本前的审批继续适用。
