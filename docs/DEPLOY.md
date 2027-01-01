# 版本发布与更新

[返回项目首页](../README.md) · [新服安装](../fresh/README.md) · [开发文档](../dev/README.md)

本文适用于已有服务器的版本更新。请在维护仓库内同步源码，不要在游戏运行目录直接 `git pull`。

## 发布流程

### GitHub 构建

PR 和 main 更新会自动运行 Checks。修改静态默认配置后，先检查具体差异，再运行 `python fresh/profile_check.py --refresh` 更新清单；CI 不代替维护者更新 hash。

在 GitHub [Actions](https://github.com/chessyflagg/vmc/actions) 中选择 **Build candidate → Run workflow → main**，可手动构建演示指南和三档客户端整合包。成功后在该次运行的 Artifacts 下载结果，包含原有 `candidate-manifest.json`（来源 commit、文件 SHA256、大小），保留 7 天。该流程不会构建完整服务端插件、读取线上实例、发布 GitHub Release 或连接正式服；真实实例指南和含授权依赖的插件继续在本机按下列步骤构建。


所有示例在维护仓库根目录运行；Python 3.11+。GitHub 下载用各自的账户 SSH 授权，部署主机使用单仓专用密钥：建议只拉取的主机用 read-only key，需要从受控维护工作区提交更新才保留 write key。不要将私钥、授权文件、真实主机参数加入 Git。初次可用 `git clone git@github.com:chessyflagg/vmc.git`。若使用专用非默认密钥，仅在本地仓库设 core.sshCommand 或 GIT_SSH_COMMAND；核实 GitHub 官方主机指纹，不关闭主机校验。

### 1. 同步源码（不触碰正式服）

    python3 ops/maintain.py sync --check
    python3 ops/maintain.py sync

仅 clean main，显示改动提交及差异，fast-forward；若有未提交/分叉，停止等待人工处理，不 reset、不强推。选定版本以后再构建。

### 2. 生成候选（选择本次变化的组件，不要每次全构建）

网页离线示范及客户端包元数据：

    python3 ops/maintain.py prepare-release --component guide-demo --component packs --out /path/to/new-candidate

仅核心自定义 Java 插件：

    python3 ops/maintain.py prepare-release --component core --jdk /path/to/jdk25 --deps /path/to/locked-deps --out /path/to/new-candidate

核心加附属插件：

    python3 ops/maintain.py prepare-release --component core --component extras --jdk /path/to/jdk25 --deps /path/to/locked-deps --extra-deps /path/to/extra-deps --resource-jars /path/to/authorized-resource-jars --out /path/to/new-candidate

实际指南实例只读生成（由实例管理员使用）：

    python3 ops/maintain.py prepare-release --component guide-instance --instance-root /path/to/server-instance --out /path/to/new-candidate

`--component extras` 单独使用需 `--progression-jar` 指定已有审核产物；仅改某个附属插件可指定 `--extra-modules tp-guard` 等。附属词库按本地授权输入和锁校验，缺少词库时不生成可部署产物。使用 `--server-root` 可代替依赖目录。部署主机如果只有 Java 运行时，编译可在有 JDK25 的维护机完成，再把候选包和清单安全传到服务器候选目录，不在游戏进程旁临时下载依赖。

候选目录必须独立且新/空；输出 `candidate-manifest.json`，记录 Git commit、组件、每项文件 SHA256/大小、候选性质。失败不产生成功清单；旧候选不自动覆盖或删除。只含 `guide-demo` 的演示不能发布。整个仓库仍是脱敏源码，真实实例覆盖及迁移需单独审核。

### 3. 发布入口（默认只读预检）

    python3 ops/maintain.py deploy --manifest /path/to/new-candidate/candidate-manifest.json --instance-root /path/to/server-instance

验证候选文件清单、SHA、提交、真实实例独立路径并输出清单哈希。**没有默认通用安装器，不会直接覆盖 JAR、配置或账本。** 原先的历史发布脚本不是通用安装器，不要直接复用。每次真实生产更新，由维护者在本机准备并审核和该版本一致的 release driver；优先调用 [通用发布流程](RELEASE-FOUNDATION.md)，只提供本次版本特有的变更清单、实例身份及验收/兼容条件。此设计是为了保留当前复杂的活动快照、权限、版本 pin 和迁移边界，而不是让远端 PR 获得任意代码执行权限。

只有明确批准后，带入已审核的本地 driver、它的 SHA256 及候选清单 SHA256，交互复核提交：

    python3 ops/maintain.py deploy --manifest /path/to/new-candidate/candidate-manifest.json --instance-root /path/to/server-instance --driver /path/to/reviewed-local-driver.py --driver-sha <SHA256> --manifest-sha <SHA256> --approved-commit <full-commit> --apply

driver 是管理员单独审核的本地 Python 文件（不从被审 PR 自动下载执行），接受 `--manifest` 和 `--instance-root`，位于源码、候选与实例之外。仅当实际有需要发布的批次、driver 正确处理下面步骤、且用户已确认，才由授权维护者执行。若还没有适配本批次的 driver，暂停在预检，绝不强行用通用复制程序。

## 发布检查清单

| 顺序 | 要求 |
|---|---|
| 目标与权限 | 正式主机/实例身份、目标版本/依赖 SHA、源码映射、权限、是否需要私有配置及数据迁移 |
| 备份 | 本次受影响文件的最新有效回退点；需要冷备时按现行工具执行；不得用旧账本覆盖玩家新进度 |
| 发布 | 网页源文件变更按正式实例构建后原子生成，玩法变更按审批窗口通知、保存、停启； |
| 校验 | 对本次变化做代表性检查，启动、日志、规则版本、玩家可见页面；检查失败时停止，必要时停用功能或执行已审核回退 |
| 收尾 | 记录实际 commit、制品SHA、上线时间、备份位置与兼容约束；保留现行和最近有效发布点 |

优先使用经核实的本地 driver 与通用流程。历史版本专用发布脚本不可直接重跑。自动化可以检查远端、构建候选、报告差异，但不允许自动把合并结果推到正式服。GitHub CI 仅负责源码/离线验证和手动候选构建，不授予生产 SSH 权限。

阅读 [维护 SOP](MAINTENANCE-SOP.md)、[备份清单](BACKUP-MANIFEST.md)、[实施状态](IMPLEMENTATION-STATUS.md)、[构建说明](../build/README.md)。

## 验证记录（2026-12-29）
本地临时Git远端实测：check 只显示差异、不改工作区，sync 正常 fast-forward，脏工作区拒绝。集成仓库真实构建离线指南和三档包，候选清单28项文件；合成实例预检通过、拒绝演示安装、篡改候选文件拒绝。没有执行真实生产 driver、没有重新运行全部 Java 构建或改变正式服。

开发者使用 [dev 工具](../dev/README.md) 独立准备环境与验证；它不执行生产发布，也不是全量实例恢复。
