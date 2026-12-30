# Java25 统一构建与最小回归

此入口只构建现有的两个主业务插件（progression、tpa-bridge），不接触正式服运行数据，不负责启动/安装/部署。支持 Windows 与 Linux，要求 Python 3.11+ 和完整 JDK 25。2026-12-29 已用 Microsoft OpenJDK 25.0.3+9-LTS 验证。

## 依赖与命令

保留 `dependencies.lock.json` 的 22 个具体依赖及校验值。其 layout 标明从已合法取得、版本匹配的 Paper 安装目录读取的位置；也可把对应 JAR 放在单独依赖目录中（用精确文件名）。脚本只读依赖，不自动下载、不修改它们、不打包第三方制品。需按其上游许可另行取得；经修改的 xApocalypse 使用锁定的特定制品，不假定原始插件同版本即可替代。
Paper 库的 Maven coordinates 可从 `libraries/<group>/<artifact>/<version>/<jar>` 路径恢复；插件依赖的版本/哈希按锁。任何依赖漂移必须由维护者审查合法来源、兼容性和许可后更新，不能跳过哈希。

从仓库根目录：
```sh
python3 build/build.py --jdk /path/to/jdk25 --deps /path/to/locked-jars --out /path/to/new-empty-output --verify
```
Windows 对应示例（Python 3.11+ 的实际命令可能是 `py -3` 或 `python3`）：
```powershell
python3 build/build.py --jdk 'C:\path\jdk25' --deps 'C:\path\deps' --out 'C:\path\new-output' --verify
```
如在持有匹配依赖的主机，`--server-root /path/to/paper-install` 可替代 `--deps`，仅从锁定路径读 JAR。输出目录必须为空且在源码仓库之外，避免误写源码/误提交制品。构建先验证依赖 SHA256 与 JDK major，再编译主插件、桥接插件，复制模块 resources，检查 plugin.yml 和 Java 25 main class，生成：
- `progression.jar`：正式文件名映射 `WastelandProgression-1.0.0-p3-rev5-release.jar`
- `tpa-bridge.jar`：正式文件名映射 `P3TpaCouponDurableBridge-1.0.0-p3-candidate.jar`
- `build-report.json`：JDK、依赖哈希、源文件与类数、制品哈希、通过的测试。
- 编译和 synthetic test-state 临时子目录。**不包含真实玩家数据。**

`--verify` 执行五项合成回归：旧活动快照/领取、世界奖池与档位、世界奖励状态及重启幂等、真实 entitlement 账本与 TPA 事务、最新加权活动失败补偿。刻意不重复所有章节/全量 Paper 运行验收。`--reference /path/to/local-release-jars` 可选，将两个已授权本地参考制品按 ZIP entry 做 SHA 比对；无参考时不假定与正式版一致。失败返回非零，禁止将失败结果用于发布。

## 维护约束

- 只在稳定源码基础上修改；制作输出的 JAR 绝不是自动发布授权。
- 当前仓库默认配置需脱敏／替换实例参数；构建产物不一定与原始正式版逐项等价。必须在真正上线前核对经授权的实例配置、权限、冻结快照与账本兼容性，并按变更风险执行非OP短路径及拒绝短路径。
- 同一 Java major 也可能有不同编译器布局或 JAR 时间戳。SHA 差异先逐 entry 比对；若 class 不同，检查功能字节码与调试属性（如 javap -v）。不要为了 SHA 一致硬覆盖源码。
- 运行时 native 插件版本锁和 fail-closed 边界不能为通过构建而绕过。历史账本永不跟随代码回退。
- 未来调整加权/奖励规则时，将对应合成 fixture 与规则一起更新并审查；不能为消除失败随意放宽测试。
- 轻量验证包括 build.py --verify 及指南维护入口；正式发布另按风险选择真实运行短路径。本文不替代正式冷备/通知/回退手册。
