# 存储、备份与恢复

## 日常维护

服务端仍使用现有冷备流程。定时备份只在无人在线、没有维护占用时执行；完成本地归档后先恢复游戏服务，随后由 Restic 在独立工作目录解包并增量加密同步至 Backblaze B2。网络上传不得增加停服时间。

容量检查每天记录磁盘实际剩余空间、世界、插件、备份、地图、日志和缓存占用；保留最近30个自然日记录（含当天）。剩余20 GiB以下（或按至少7日趋势估计30日内到达20 GiB）为预警，10 GiB以下为紧急，暂停新冷备及远程解包，保留最后可用备份，不自动删除世界或关停游戏。可选 NapCat 私聊异常通知，结果同时写入本地状态文件，不依赖聊天助手。

```sh
cd /path/to/instance
python3 restic_backup.py --root . capacity
cat .maintenance/capacity.json
cat .maintenance/remote-status.json
python3 restic_backup.py --root . status
```

如无法联网、B2额度不足或同步失败，查看日志和状态，先修复原因再执行 `sync`。本地默认仅保留最新一份完整冷备（`keep: 1`）；新归档校验成功后才可轮换旧包，最新有效冷备始终保留。即使启用远程归档清理，也不删除配置要求保留的本地冷备。重要变更前按需另留专项回退点。

冷备默认凌晨04:05、05:05、06:05、07:05尝试，11:05、14:05、17:05为空服补偿窗口；当日已有校验通过的手动或自动冷备时跳过，仍只保留最新一份。不强制踢玩家、不改变远程同步时间。

## 异常通知（可选）

本地已具备 NapCat 的实例可通过 OneBot HTTP 私聊向指定维护者发送异常通知，不需要新增守护进程或公网端口。每10分钟由 cron 调用 `maintenance_alert.py`，正常时不发消息；异常首次出现、级别改变或恢复时合并通知，同一状态不重复发送，发送失败或结果不明至少间隔1小时再尝试。

| 事项 | 通知条件 |
|---|---|
| 磁盘 | 低于20 GiB或预测30天内达到警戒线；低于10 GiB紧急 |
| 冷备 | 最新带校验清单的完整冷备超过48小时未更新 |
| B2容量 | 6 GB预警、8 GB暂停；9 GB保守预估上限仍由备份工具执行 |
| 异地备份 | 有待同步本地冷备且上次成功超过48小时，或连续3次检测为失败 |
| 服务 | MC连续3次检测失败（约20–30分钟）；主动维护期间不报停服 |
| 资源世界 | 宿主重置健康状态标记异常 |

配置方法：仅在 NapCat 容器内启用 HTTP Server（监听 `127.0.0.1:3107`，关闭 CORS 和 WebSocket，使用独立随机 token）；保留原有反向 WebSocket，不映射新端口。将 `ops/maintenance_alert.py` 放入实例根目录，创建 `~/.config/vmc-alert/napcat.json`（权限600），填写以下示例中的实际值。运行者应有现有容器的 docker exec 权限。无需把 QQ、token 或私有通知配置提交 Git：

```json
{"container":"napcat","port":3107,"token":"YOUR_PRIVATE_RANDOM_TOKEN","recipient":123456789}
```

```sh
cd /path/to/instance
python3 -B maintenance_alert.py --preview
python3 -B maintenance_alert.py --test-send
cat .maintenance/alert-status.json
crontab -l | grep VMC_ALERT
```

调度示例（路径替换为实例实际绝对路径）：

```cron
3,13,23,33,43,53 * * * * /usr/bin/python3 -B /path/to/instance/maintenance_alert.py --root /path/to/instance >/dev/null 2>&1 # VMC_ALERT
```

如维护者已有独立的主机清理状态 JSON，可通过可选参数 `--host-status /path/to/cleanup-status.json` 汇总连续失败及超期检查；未配置时保持原MC通知行为。该文件只包含任务状态、时间戳和聚合结果，不含任何凭据或真实文件内容。

测试消息须由维护者确认收到。若未收到，先确认 NapCat QQ 登录和私聊可达，再检查容器内 HTTP 端口、配置权限、token、`alert-status.json` 中的 checked_at 和 delivery。通知与 MC 同主机：宿主机掉电、断网或 NapCat 离线时无法保证发送；本地状态仍保留（宿主运行时），恢复后按状态重试。需要检测整机离线时另配外部监控；本方案不依赖聊天助手、不访问 B2、不改变游戏状态，不启用自动付费或数据清理。若不再需要通知，移除带 VMC_ALERT 标记的 cron 行，并在 NapCat 网络配置中关闭专用 HTTP 接口。

## 配置 Backblaze B2

使用独立私有桶及桶级应用密钥，需 list/read/write/delete files 能力，具备查看桶文件版本及未完成分片的权限。S3 兼容端点以控制台为准，优先使用 S3；若目标主机 S3 连接不稳定，可将 RESTIC_REPOSITORY 改为 `b2:YOUR_BUCKET:volcano-restic`，工具自动映射 B2 原生 API 凭据。两种后端指向同一桶与前缀时切换前先用 snapshots 验证，不得重新 init。Restic 口令必须独立于应用密钥并离线保存；口令丢失无法解密备份。示例配置保存在 `~/.config/vmc-restic/credentials.json`（600权限）：

```json
{
  "AWS_ACCESS_KEY_ID": "YOUR_KEY_ID",
  "AWS_SECRET_ACCESS_KEY": "YOUR_APPLICATION_KEY",
  "AWS_DEFAULT_REGION": "us-west-004",
  "RESTIC_REPOSITORY": "s3:https://s3.us-west-004.backblazeb2.com/YOUR_BUCKET/volcano-restic",
  "RESTIC_PASSWORD_FILE": "/home/YOUR_USER/.config/vmc-restic/password",
  "B2_BUCKET_ID": "YOUR_BUCKET_ID"
}
```

从仓库将 `ops/restic_backup.py` 放到服务端目录的 `backup.py` 和 `backup_manifest.py` 旁边；如需备份工具本身，将它加入现有 `backup-config.json` 的 `extra_paths`。将官方 Restic 二进制安装到 `~/.local/bin/restic`，或在私有配置中填写 `restic_binary` 的绝对路径。Linux 上低优先级运行。首次部署对空桶执行 `init`，随后 `sync --upload-only` 进行低流量验收；确有必要且免费额度充足时才用 `sync --initial-verify` 作完整恢复。现有仓库绝不能重新初始化。完整恢复校验及按需启动验证后，创建 `.maintenance/restic-cleanup-enabled` 才可清理已同步本地包。恢复目标必须是实例外全新目录。

配置 `backup-config.json` 的 `min_free_gib` 为10；每日容量检查、冷备同步与每周元数据审查按实际免费余量运行。存在下载保护时仅执行 `review` 和 `sync --upload-only`，不定期执行整库数据下载；整理须先核实免费额度。

以 10 GB 免费额度为目标，按桶所有对象版本及已上传未完成分片测量使用量；6 GB 预警、8 GB 暂停新增上传（额度确认后才整理），预测整个待上传归档逻辑大小+100 MB余量超过9 GB时停止上传。此为保守的桶级预算，不代表账户其他桶不会产生费用；在 B2 网页控制台另设账户级 Caps & Alerts。默认保留最近2份、最近3个有备份的日期及2个周备份（重叠去重）；达到8 GB时优先取消周备份保留，仍保留最近2份及3个备份日期。暂不保留月备份。每周检查容量，确认免费额度后才执行 `maintain`；常规不再强制每月下载抽检。付费额度不接受超出时，必须先确认 B2 账户级价格上限为 $0；首轮验收前可使用 `sync --upload-only`，只上传新数据及读取必要元数据。本地完整备份暂保留。首轮恢复需先确定每日/月度免费下行余量，按需分批，完整恢复验证前不启用清理标记。若重组才可释放空间，等足够免费额度再由管理员决定，不自动扩大预算。生命周期只回收仓库前缀下隐藏/旧版本（1天）和7天未完成分片，不设置当前对象按上传日期自动过期。

## 低流量验收（免费额度优先）

备份上线不强制整库下载。首次可先运行 `sync --upload-only`，确认冷备 SHA-256、上传成功、远端快照与归档标签对应，再进行以下验收：

1. 检查 Restic 仓库结构（`restic check --with-cache`，不加 `--read-data`）。该命令仍可能读取缺失的元数据，执行前确认预算；如缓存和远端对象清单可用，也可核对对象大小及缓存对象 SHA-1 后在离线副本上验证结构。
2. 用独立目录恢复少量代表文件（配置、任务或领地数据、世界元数据），逐个与原冷备 SHA-256 比对。优先复用已完成的样本；部分写入的文件不得算作成功。仅在明确有免费额度时追加抽检，不能把文件逻辑大小视为下载量上限。
3. 验收结果区分“结构通过 + 样本通过”和“完整恢复通过”。前者验证仓库可读、索引引用存在及已抽检文件，不能证明所有加密数据包都完好，更不能证明服务器能够完整启动。

正常运维以低流量验收为主；完整恢复及 `check --read-data` 仅在确有必要、免费下行余量已确认时执行。不为验收消耗整库流量。严格零费用模式继续保留下载暂停标记，上传照常；基础验收不能伪造完整恢复标记或自动授权删除本地最后一份有效冷备。保留本地兜底、存储清理及重组应另按当前预算决定。

## 恢复

原主机可使用：
```sh
python3 restic_backup.py --root . status
python3 restic_backup.py --root . restore SNAPSHOT_ID --target /path/to/new-empty-restore
```

若原主机丢失，在新主机安装 Restic，使用离线保存的恢复口令和重新创建的同桶密钥，配置同一仓库 URL 后执行 `restic snapshots` 和 `restic restore SNAPSHOT_ID --target /path/to/new-empty-restore --verify`。恢复目标含原冷备文件树；找到其中的 `.vmc-restore.json`，其同级目录即实例。先检查 Java/Paper 版本、网络端口、插件外部服务地址和实例启动方式，再在隔离端口启动。禁止直接覆盖运行中的正式服。核查世界、玩家进度、领地、任务奖励、科技数据库及插件配置后，再切换正式入口。凭据不写入仓库、备份或日志。

## 世界容量治理

- 先使用 Minecraft 原生边界限制新增探索；原有地图不裁剪。边界参数为**直径**，不是半径。调整前检查玩家（含离线）、领地全区块范围、home/公共传送点、NPC、未来章节、区域、事件、空投以及跨维度传送。确认并保存原边界，调整后读取实际生效值；先扩大而不是删除区块来处理边缘问题。
- 主世界建议中心(0,0)，直径24000；下界和末地按实际既有探索、跨维度门和任务范围单独评估，不用简单按比例缩小到会截掉现有世界的范围。当前正式服下界直径6400、末地直径10000；调整需核实各维度实际坐标和门的映射。通过控制台 `execute in minecraft:overworld run worldborder get` 查询，`execute in minecraft:overworld run worldborder set 24000` 设置，回退时使用原直径及原中心。其他维度使用 minecraft:the_nether / minecraft:the_end；须检查当前版本行为。
- BlueMap 保留已有范围掩码、低线程及有人在线暂停渲染设置；地图缓存可以重建，但应优先用原生清理操作，不动世界存档。
- [Chunky](https://github.com/pop4959/Chunky/wiki/Trimming-chunks)：仅在磁盘增长确有压力或需要有限区域预生成时使用。不得全图预生成或自动裁剪。先明确同一维度、中心、形状和半径，预览范围，对照保护名单并完成独立可恢复备份。建议对隔离副本检验，再停服裁剪；核对实际版本支持的 `chunky world`、`chunky center`、`chunky radius`、`chunky trim` 命令；有不确定区块则保留。
- [MCA Selector](https://github.com/Querz/mcaselector)：专项离线分析工具。先确认所用版本兼容实际世界 DataVersion；仅在复制出的地图打开，不按低 InhabitedTime/最后访问时间直接批量删除。保护所有领地、玩家建筑、机器、村民、交通线、任务设施及周边缓冲区，排除跨维度传送口；生成明确候选清单、复核后才裁剪。正式世界停服且备份验证后才允许覆盖；不得自动使用。
- 资源世界：当从第4章解锁独立资源世界。设有限边界、明确重置周期和公告，禁止永久领地/关键任务绑定；重置只针对专用资源世界，绝不重置主世界或共享任务进度。
- CoreProtect：若插件启用且实际有审计数据增长，原则上只保留30天。按官方文档在无人在线时运行 `co purge t:30d`，先确认版本支持及数据库类型；首次用备份后小范围验证，确认后再做定期清理。数据库压缩/优化只在实际需要且后端支持时执行，不能假定 DuckDB、SQLite 和 MySQL 共用清理指令。若只有历史数据目录而没有启用插件，不为几MB遗留数据额外安装插件或直接改库。

参考：[Restic 官方文档](https://restic.readthedocs.io/en/stable/)、[Backblaze Restic 配置](https://www.backblaze.com/docs/cloud-storage-integrate-restic-with-backblaze-b2)、[CoreProtect 指令](https://docs.coreprotect.net/commands/)。

### 免费额度保护

可使用 `.maintenance/restic-billing-hold` 暂停所有远程操作；确认账户级费用上限后，`.maintenance/restic-data-read-hold` 仅允许 `status`、`review` 及 `sync --upload-only`，禁止下载型校验、整理或恢复。额度不足时保留本地备份，暂停而非产生费用。

### B2 保留与清理操作

`restic_backup.py --root . review` 只查询 B2 对象元数据并写入 `.maintenance/remote-capacity.json`，不下载数据包或删除对象。下载保护存在时，周任务只运行此检查。6 GB 预警，8 GB 停止新增上传，预测达到9 GB则提前拒绝。

当账户实际每日/月度免费下载余量和$0费用上限均已确认后，管理员可临时移走下载暂停标记，运行 `restic_backup.py --root . maintain`，完成后恢复标记。该命令先预览保留快照，再清理无引用数据包（`--max-repack-size 0 --max-unused unlimited`），不会主动对部分使用的数据包重组；仍需要读取少量元数据，不能把它当成零下载。仓库数据包只有完全不被保留快照引用才会删除，B2 隐藏版本生命周期清理后才体现实际空间下降。若无法释放足够空间，暂停而不是突破额度，不手工删除 Restic 对象。

新快照仅在稳定资源世界状态明确时精确排除其可再生地形、实体及 POI；本地冷备仍保留完整内容。恢复需按[资源世界异地备份说明](RESOURCE-BACKUP.md)重建该维度。边界、区块审查和正常重置见[世界治理指南](WORLD-GOVERNANCE.md)。

## 候选与测试目录收尾

不定期扫描并删除整个历史工作目录。每次版本发布收尾时，将已退休的测试实例与正式服、正在开发的候选明确区分，只清理已核实可重建的静态依赖和临时编译输出。保留源文件、配置、有效回退点、验收证据及真实观察基线。

共享测试依赖可以按内容散列归档一次，记录每个原始路径及 SHA256，恢复时逐项核验且不得覆盖现有版本。正式 Paper 启动文件按版本锁定的精确制品恢复，不盲目用最新版替换。已有可靠种子档无需再压缩整套实例。清理需先预览清单确认范围、验证恢复来源、检查实例未运行，再执行精确文件去重；无确定恢复来源的历史制品保留，必要时人工核对。不新增自动递归删除工作目录的定时任务。
