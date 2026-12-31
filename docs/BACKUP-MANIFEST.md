# 备份与恢复

[返回项目首页](../README.md) · [安装与部署](../fresh/README.md) · [版本发布](DEPLOY.md)

备份保存实际游戏世界和服务器状态，用于灾难恢复或迁移。源码仓库用于维护玩法，两者不可互相替代。备份及实际配置仅供管理员持有，**不得提交 Git 或公开分享**；异地储存时建议使用加密存储。

## 配置

使用 Python 3.12+。将 `ops/backup-config.example.json` 复制到服务器目录，命名为 `backup-config.json`，然后按实例调整：

| 参数 | 含义 |
| --- | --- |
| `root` | 服务端实例目录，相对于配置文件的位置 |
| `backup_dir` | 备份位置，可为实例外的独立磁盘目录 |
| `keep` | 保留的完整备份数量，示例配置为 1（无配置时工具默认 2） |
| `profile` | `vmc` 校验完整末世服及网页清单；`instance` 用于独立或未安装网页的服务器 |
| `mode` | `offline` 手动停服后备份；`live` 使用已有 Linux tmux 冷备适配 |
| `schedule_hours` / `schedule_minute` | 自动备份的时间，示例 04:05、05:05、06:05、07:05，加 11:05、14:05、17:05 空服补偿窗口 |
| `min_free_gib` | 最低剩余空间（GiB） |
| `extra_paths` | 额外备份的实例相对路径，不包括备份目录本身 |
| `live` | 当前实例 tmux socket/session、游戏端口及可选主机校验 |

`backup-config.json` 与备份输出目录默认不纳入 Git。查看当前选择范围：

```sh
python ops/backup.py --config /path/to/server/backup-config.json paths
```

## 创建备份

手动模式先正常停止服务端，然后执行：

```sh
python ops/backup.py --config /path/to/server/backup-config.json create --stopped
```

Linux 已有与 VMC 一致的 `status.py`、`start.sh`、tmux 及 watchdog 时，可用 `mode: live`。命令使用原有冷备过程：确认无人在线、控制台未被占用 → 保存并正常停服 → 归档及校验 → 恢复原进程 → 校验保留点后按数量轮换。如果有玩家在线，不强制停服。当日已有 SHA256 校验通过的维护冷备也计入每日一次，无需再次停服。

```sh
python ops/backup.py --config /path/to/server/backup-config.json create
```

定时入口由配置生成，只在 Linux 管理本用户的 crontab；不覆盖其他定时任务：

```sh
python ops/backup.py --config /path/to/server/backup-config.json schedule
python ops/backup.py --config /path/to/server/backup-config.json schedule --install
```

`live` 模式每天首次成功后停止当天重试。`offline` 侦测游戏端口及本机 Java 进程，仍应由服主明确正常停服；定时备份只会在已停止时执行。备份失败不删除旧备份，日志位于实例 `.maintenance/backup.log`。备份目录独立设置后可复制到其他授权存储，但不会自动上传。

## 查看与校验

```sh
python ops/backup.py --config /path/to/server/backup-config.json list
python ops/backup.py verify /path/to/backup.tar.gz
```

创建时同时生成 SHA256 校验文件。`verify` 检查压缩包校验值及必要成员；历史备份可能缺少当时尚未存在的网页模块，报告会显示与当前清单的差异。若缺失校验文件，可提供以前独立保存的可信 `--sha256`；无法取得时才选择 `--allow-unverified`，不把重新计算的未知哈希误当作已知校验值。

## 恢复

```sh
python ops/backup.py restore /path/to/backup.tar.gz --target /path/to/new-server
```

恢复入口验证备份 SHA256 并安全解包到一个全新的目录。目标必须不存在，不覆盖正在运行或已有游戏实例中的任何文件；成功后生成 `.vmc-restore.json`，记录此次恢复，不启动游戏。归档内原始世界、插件、账本、权限与配置保持原样。

迁移到另一台主机时，安装与 Paper 匹配的 Java 25，确认 EULA、监听地址、语音及 Web 服务端口、防火墙、插件私有配置后，从新目录运行：

```sh
java -Xms2G -Xmx6G -jar paper.jar --nogui
```

首次启动 Paper 会获取所需运行库。**不要直接执行归档中旧主机专属的启停脚本**，尤其不要在同一主机用原端口启动恢复实例。已有正式服需要恢复时，先停止并保留最新现场，验证新实例后再人工切换目录/服务，不提供覆盖当前世界的无确认命令。恢复不等于全量游玩验收。

## 保存范围

- 世界、玩家存档、插件及数据、科技研究、权限、Paper 制品与配置。
- `vmc` 范围同时包含八个网页生成模块、规则内容、静态资源、客户端包、授权皮肤、运维脚本及可选兼容页面、补丁。
- Java 安装、Paper 缓存/运行库、生成地图瓦片、滚动日志、历史测试目录及旧备份不重复归档。
- 当前工具及实际备份配置可作为后续备份的可选成员一并保存，但其输出绝不提交仓库。

## 开发维护

`ops/backup.py` 是通用入口；`ops/backup_manifest.py` 维护完整 VMC 的必需文件；`ops/daily_backup_live.py` 保留 Linux 现有冷备启停与排他机制。已有生产适配器可将这三个文件放在实例目录（将 live adapter 命名为 `daily-backup.py` 以兼容旧定时入口），设置本地配置。原来 `ops/patch_daily_backup.py` 是历史迁移参考，不再作为新安装入口。

```sh
python ops/test_backup.py
python ops/test_backup_manifest.py
python ops/daily_backup_live.py --self-test
```

已用合成数据验证备份、检查、轮换、恢复、拒绝既有目录及归档越界；另使用 2026-12-28 最新完整备份在新目录恢复了 1,630 个归档条目，SHA256、Paper 核心及世界/插件目录均核对通过，测试副本已清理（未启动或覆盖正式服）。正式服定时入口已切换为原时段的新脚本，2名玩家在线时仅进行了只读预检，下一次实际自动冷备仍待执行。实际运行时请以本机配置和备份状态为准。
