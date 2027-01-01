# 安装与部署

[返回项目首页](../README.md) · [开发文档](../dev/README.md) · [已有服务器更新](../docs/DEPLOY.md)

本文用于安装全新的 VMC 服务器。初始化后，新世界从第一时代、第一章开始，任务进度及玩家数据为空。迁移已有服务器请使用独立备份，而不是本安装流程。

## 1. 环境与依赖

| 项目 | 版本 |
| --- | --- |
| Minecraft / Paper | 26.4.1（Paper build 81 Alpha） |
| Java | JDK 25 |
| Python | 3.11 或 3.12 |
| Git | 用于获取源码 |

通过 HTTPS 克隆源码（私有仓库需先取得访问权限），并安装 Python 依赖：

```sh
git clone https://github.com/chessyflagg/vmc.git
cd vmc
python -m pip install -r dev/requirements.txt
```

根据[依赖获取指南](../dev/DEPENDENCIES.md)下载对应版本的插件并重建两个上游补丁。安装器会校验文件哈希；Paper 可由安装器下载。第三方 JAR 不随本仓库分发。

提供授权的 Slimefun 中文词库目录。若还需从源码构建 GuideLocale 或 MechanicalLocale，请准备相应授权资源，详见[插件构建](../build/OPTIONAL-PLUGINS.md)。

## 2. 初始化服务器

在仓库根目录运行以下命令，将路径替换为本机实际路径。阅读并同意 [Minecraft EULA](https://aka.ms/MinecraftEULA) 后使用 `--accept-eula`。

```sh
python fresh/setup.py --out /path/to/vmc-server --assets /path/to/authorized-jars --jdk /path/to/jdk25 --locale-dir /path/to/authorized-translation --accept-eula
```

| 参数 | 说明 |
| --- | --- |
| `--out` | 新建的服务器目录，不覆盖已有实例 |
| `--assets` | 授权依赖 JAR 目录，可重复指定 |
| `--jdk` | JDK 25 安装路径 |
| `--locale-dir` | 授权中文词库目录 |
| `--port` | 游戏端口，默认 25565；25579 为预留测试端口 |
| `--candidate-manifest` | 已构建的自有插件清单，可选 |
| `--private-resources` / `--resource-jars` | 构建汉化插件所需的授权资源，可选 |
| `--offline-auth` | 显式关闭正版验证，可选 |

安装器会准备服务端配置、生成固定种子的初始世界和营地、构建所需的自有插件，并初始化第一章任务。若缺少依赖，按提示补齐后在新目录重试。

## 3. 启动与联网

进入生成的服务器目录，使用 JDK 25 启动：

```sh
java -Xms2G -Xmx4G -jar paper.jar --nogui
```

默认监听 `127.0.0.1:25565`，仅供本机测试，正版验证开启。控制台执行 `stop` 可正常停止服务器。

对外开放前，按部署环境设置监听地址、防火墙与访问权限。离线认证需另外做好身份和访问保护。语音聊天及 BlueMap 网页服务默认不对外开放，地图资源也不自动下载；如需使用，请按各插件配置调整。

## 4. 首次运行检查

在控制台执行 `wq status`，确认第一章开放、其他章节锁定，已完成章节数为 0/16。检查日志中 `SEASON_ACTIVE` 和 `TPA_COUPON_INSTANT_READY`，随后使用普通玩家测试任务、NPC、领奖及传送。

目前已在独立 Paper 实例完成核心启动验证；没有逐章实测通关，普通玩家完整任务流程仍待实测。详细结果见[验证记录](VALIDATION.md)。

初始世界使用固定新种子、基础营地、NPC 及任务地标，不复用原服务器建筑和玩家存档。换用其他地图需重新配置相关任务坐标。

## 5. 后续维护

- [更新已有服务器](../docs/DEPLOY.md)：按版本发布增量修改，保留当前世界及玩家进度。
- [本地开发](../dev/README.md)：开发者按需创建测试实例，不必每次初始化完整世界。
- [玩家指南](../guide/README.md)及[客户端整合包](../packs/README-REBUILD.md)：根据实际实例单独生成。
- [备份与恢复](../docs/BACKUP-MANIFEST.md)：迁移原服务器时需保留世界、玩家与任务数据。

新服配置位于 `fresh/`。修改玩法应从[配置归属表](../docs/RELEASE-FOUNDATION.md)指向的唯一源文件开始，执行 `python ops/config_sources.py --write` 后检查差异。若新服静态输入确有变化，审核后执行 `python fresh/profile_check.py --refresh`，再运行不带参数的检查。奖励目录的版本绑定需要单独核对。参见[初始化设计](../docs/FRESH-SERVER-ROADMAP.md)。

## 资源世界

默认从第4章解锁，自动重置已启用。新实例需使用当前源码构建的 WastelandProgression，不可拿旧发布 JAR 冒充含资源世界功能的版本。按[世界治理指南](../docs/WORLD-GOVERNANCE.md)配置宿主调度与保留策略；fresh 初始化不自动安装生产维护定时任务。
