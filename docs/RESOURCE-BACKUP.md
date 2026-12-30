# 资源世界的备份与恢复

本地冷备仍完整，包括任何资源世界地形，校验成功后轮换，默认留最新一份。异地 Restic 同步在已校验冷备解包后的 staging 中进行。仅当冷备中的 plugins/WastelandProgression/resource-state.json 可确认世界标识、seed、epoch、UID、下次重置日期及 OPEN 状态时，才排除固定 vmc:resource 目录下的 region/、entities/、poi/。保留世界配置、生成设置、边界、全部玩家数据、其他维度及任务、科研、领地账本。状态缺失、关闭、版本未知或路径不符时按全量处理。目前未配置资源世界 BlueMap，地图缓存本来不在备份范围（仅保留指南源和兼容页面）。

容量按实际保留普通文件逻辑字节（新增清单、安全余量亦计入）估算，不把已排除地图算作上行负载。仍执行 [存储与额度保护](STORAGE-MAINTENANCE.md) 的6/8/9GB阈值、账户零费用与下载暂停约束；估算不是实际去重后字节数保证。

## 恢复

本地恢复工具恢复全部完整文件。新远端快照标记 offsite-profile:persistent-plus-resource-rebuild-v1，根目录 .vmc-offsite.json 记录原归档 SHA、资源状态与精确排除路径，并标明 rebuild_required=true。Restic 文件验证仅证明快照内保留数据，并不能证明已排除地图恢复成功。

免费额度核对后恢复到独立目录和隔离端口。插件启动必须识别 marker 并闭锁资源入口；明确核对可再生配置，调用宿主 resource_reset.py --root /path/to/restored-server --rebuild（只允许符合当前失败状态和世界身份的修复），验证新 epoch/UID 与营地回归，再归档 marker 并开放。原保存在资源世界内的离线玩家必须安全回主世界。旧维度未能载入或身份不符时，停止并人工排查，不盲删。旧快照不自动重写；没有 resource marker 时沿用原恢复说明。

## 调度互斥

宿主脚本复用 live 冷备同顺序 POSIX flock：.maintenance/backup.lock、backups/.vmc-backup.lock，以及对应 Restic 工作目录 .vmc-backup.lock。锁须持续持有直到匹配的终态结果；占用、玩家在线、交互控制台或已有维护 hold/request 时延期。保持唯一宿主调度入口，不依赖 Java FileChannel 与 POSIX flock 的互通假设。

## 验证

代表测试：

    python3 -B ops/test_resource_offsite.py
    python3 -B ops/test_sync_policy.py

前者使用本地空临时 Restic 仓库（可指定 RESTIC_TEST_BINARY），后者使用真实合成冷备与模拟远端。均不读取真实 B2 凭据或连接远端。完整恢复及资源世界重建兼容性仍需按[世界治理指南](WORLD-GOVERNANCE.md)验收。
