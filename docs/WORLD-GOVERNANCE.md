# 世界治理与资源世界

主世界、下界、末地长期存续；单独的采集世界可周期重置，便于资源补充和控制容量。升级前确认当前配置、玩家状态及有效本地冷备，不自动将模板覆盖到既有实例。

## 永久世界边界与回收

建议原生方形世界边界以 (0,0) 为中心，主世界半径12000格、下界3200格、末地5000格。下界与主世界传送比例为1:8，本项目一次原生设置及读回已确认直径24000/6400/10000；其他实例实际边界应按已有地图、离线玩家、领地、传送点及门户复核，不能照抄建议值后裁剪。边界只是限制新增探索，不等于永久地图占用上限。

只读审查（模板实例世界名为 wasteland）：

    python3 -B ops/boundary_audit.py --root /path/to/server --world wasteland --deep --nether-radius 3200

输出包含已有区域范围、可回收候选、未知保护信息及可释放空间估计。报告含真实区块与保护范围等敏感信息，应保存于运维私有目录，不提交 Git。每月或容量预警时按需刷新最近一份，无需自动删除。可安排每日调用以下只读包装器，它仅在新的月份或容量预警且间隔至少7天时执行扫描，原报告覆盖保存于 .maintenance/boundary-report.json。

    python3 -B ops/boundary_review.py --root /path/to/server
依赖 PyYAML；未知数据、数据库存在活动日志或版本不兼容时跳过对应判定。其他世界名或插件配置需先核实别名和数据结构。

保护范围核对通过后，在无人在线、无交互控制台时，保留每个维度原始 world_border.dat、中心和直径读回值。原生命令示例（参数是直径）：

    execute in minecraft:overworld run worldborder set 24000
    execute in minecraft:the_nether run worldborder set 6400
    execute in minecraft:the_end run worldborder set 10000
    save-all flush

设置后核验三个维度实际边界和门户行为。回退用同样原生命令恢复原直径和记录的中心，不直接编辑正在加载的 NBT；有玩家重新进入时避免擅自缩小边界。此仓库提供只读审查工具，不安排边界自动应用和永久世界周期重置。

- 边界外候选只有在兼容、远离边缘、保护信息完整、明确未使用、有效独立回退点及人工确认全部满足时才考虑回收。
- 边界内只筛选，不自动删除：未圈领地也可能存在建筑或门户。
- Chunky/MCA Selector 版本适配须在副本验证；兼容未证实不得删除正式地图。

## 资源世界

固定键 vmc:resource，Paper 26.4 的目录为 wasteland/dimensions/vmc/resource。依赖锁定 Multiverse-Core 5.9.0，复用主世界物品、经验和末世战斗规则。第4章解锁、1500格半径，每14天轮换一次。不启用单独库存或 BlueMap 地图，不做全图预生成。

已有实例合并相应配置键，不覆盖整个插件配置；新实例默认值见 fresh/configs（通用插件内置默认仍关闭，单独安装时需要完整配置并启用原生防护）：

- WastelandProgression：resource-world.enabled: true、min-chapter: 4、radius: 1500、reset-days: 14、auto-reset: true。核对营地安全坐标。
- xApocalypse 的 enabled-worlds 加入 vmc_resource；LandClaimPlugin 的 claiming.blockWorld 加入 vmc_resource。
- 玩家在联络员附近32格内，或在本人已登记营地32格内且位于自有领地时，使用 /wq resource enter 进入。/wq resource navigate 指南针导航；/wq resource return 返回出发地点（落点、领地及世界身份不合法时退回联络员）；/wq resource return-contact 明确返回联络员附近。传送5秒内可转动视角、在0.3格内轻微移动；移动超范围、受击、攻击、其他传送、战斗冷却或领地状态改变会取消或使用安全回退点。只加载已生成的返程区块，不强制永久加载。原营地与传送券数据不修改。
- 资源世界内手册提供两个返程入口、状态及下次重置时间、个人任务/活动/科技/帮助查询。已有日常委托的普通非地点前置阶段可累计（采集、合成、烧炼、钓鱼、击杀），最终原生交接、接取和领奖留在主世界；剧情、区域和世界任务规则不改变。普通僵尸战利品共用原主世界40次有效击杀/北京日及保底，特殊活动不新增产出或配额。TPA只允许同维度，继续使用原TPHandler及战斗、领地检查。
- 正常下线在同一OPEN周期可回原位置继续探索；战斗断线仅在同一OPEN/CLOSING周期内保留原位置并重新施加10秒冷却；已重置、关闭或身份不符时安全回联络员附近。入口8格小范围拒绝敌对生物刷出及战斗，外围怪物规则不变。死亡及物品由现有规则处理。
- 重置前带走物资，禁止在资源世界建立长期营地或存储。主世界及其他维度不在重置范围。

维护者将 ops/resource_reset.py 放入已配置的 Linux live 实例，确认对应备份目录及 Restic work。它依赖既有 backup.py/tmux/status.py、backup-config.json 中正确的 live.expected_host，且只操作固定资源维度。没有生产 launcher 的 fresh 初始化只部署插件和配置，不设置 cron；须先配置和验证 live 适配器。

    python3 -B resource_reset.py --root /path/to/server --preview

C4 解锁且全服空闲后，唯一宿主调度器可首次开辟资源世界。每14天提前24小时与10分钟提示，截止关闭入口，等待全服空闲。重置须存在对应 epoch/seed/UID 且校验通过、不超过48小时的有效本地冷备。无有效冷备、玩家在线、维护 hold 或互斥锁占用即延期，不踢玩家、不强制停服。首次开放后观察真正的玩家进出及保护效果。

管理员也可在符合上述条件时显式监督重置：

    python3 -B resource_reset.py --root /path/to/server --supervised-reset

重置后核验新 seed/UID/epoch、半径及营地回归，主世界不改变。配置修改后在空服正常重启，勿热重载。可配置宿主定时调用（例如每5分钟），禁止并行部署其他重置插件。

## 故障与人工维护

plugins/WastelandProgression/resource-state.json 可查看 epoch、seed、UID、状态及下次重置时间。发生 FAILED/RESETTING 或未知维护请求时，不盲目删除或重复发起重置；核对日志、维护请求/结果与同周期本地冷备。出现异地恢复标记时保持闭锁，按[资源备份恢复](RESOURCE-BACKUP.md)说明明确执行重建并检查返回联络员附近。失败未解决之前，不开放资源入口。

首次引入、升级 Paper/插件兼容、B2 额度告警、真正需要永久世界回收及灾难恢复由维护者处理；常规仅关注异常，无需每日检查。

### Multiverse 首次导入既有主世界的注意事项

首次启用时可能自动调整原有维度的出生点。在导入前记录永久维度原始出生点；如发生调整，按已记录原值恢复，并将三个永久维度的 adjust-spawn 设置为 false。对原有重生机制不应由 Multiverse 接管的实例，关闭 default-respawn-in-overworld、default-respawn-within-same-world、enforce-respawn-at-world-spawn；资源世界仍由自定义资源模块负责返回联络员附近。核对各维度实际原值和配置，不应盲目设为某一坐标。首次正式上线已完成真实创建及OPEN状态核验；真人体验和首次周期自动重置仍按运行情况观察。
