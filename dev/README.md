# 本地开发与隔离测试

这是维护和测试环境，不是完整 VMC 开服包，也不是现行正式服的灾备。测试目录必须位于源码仓库和任意真实实例之外，独立世界、独立配置、独立端口；不导入玩家身份、世界、领地、任务账本或私有反馈。

## 第一次准备

1. 安装 Git、Python 3.11/3.12、Java 25（编译需 JDK）。在仓库根目录安装 Python 依赖：`python -m pip install -r dev/requirements.txt`（建议自己创建 venv；不修改系统 Python）。
2. 选择新的本地开发目录。以下从 PaperMC 官方下载准确的 26.4.1 build 81 ALPHA（与当前验证版本相同，固定 SHA256；不自动选最新）。也可使用有权获取的本地原版 Paper jar。
3. 阅读 [Minecraft EULA](https://aka.ms/MinecraftEULA)，同意后才使用 --accept-eula 或手动设本地 eula=true。

```sh
python ops/dev.py setup-dev --root ../vmc-dev --jdk /path/to/jdk25
python ops/dev.py dev-server --root ../vmc-dev --jdk /path/to/jdk25
```

只启动前台本地测试服，监听 127.0.0.1:25589，默认正版认证，输入 stop 正常停止。没有终端外的保活/自动部署。若需离线认证，可在新建时明确添加 --offline-auth（仍限本机）。使用其它端口用 --port，拒绝常见正式端口25565/25575。默认空插件、独立平坦测试世界，不能假装已加载 VMC 全部玩法。首次启动 Paper 自行取得其官方依赖；本工具不使用生产缓存/配置，除非开发者明确提供已授权的本地编译资产。

### 加入需要测试的插件

```sh
python ops/dev.py setup-dev --root ../vmc-dev-land --jdk /path/to/jdk25 --assets /path/to/authorized-jars --plugin LandClaimPlugin --plugin TPHandler
```

--plugin 可重复，使用 [server-lock.json](server-lock.json) 中插件 name，自动选择硬依赖，校验所给 JAR 名称/SHA/插件名称/版本/依赖。只复制选择的插件及精确构建库。--assets 可重复指定平铺 JAR 目录，或有明确授权的本地 Paper 布局（只读取锁定的 plugins/ 与 libraries/ 路径）。来源页面与当前实际版本见清单；没有确认直接下载链接/许可的插件不会被自动抓取或重新分发。Paper 可通过 --paper-jar 配合 --offline 使用本地同 SHA 文件。缺项明确指出，不静默换新版。

测试修改过的自有插件，先用 `ops/maintain.py prepare-release` 生成新候选清单，再通过 `setup-dev --candidate-manifest /path/to/candidate/candidate-manifest.json --plugin WastelandProgression ...` 创建新的隔离测试实例；校验候选文件 SHA，同时按当前清单获取所需硬依赖。私有词库、实例区域与启用签名需由维护者提供安全的合成/授权配置。不能仅因新服启动就宣称全部世界任务已重建。对多人、NPC、领地、战斗、数据库的实际机制测试仍需在独立实例中做代表性路径；本机 loopback 并非第三方插件的完整网络沙箱，勿运行未经信任的 JAR。

## 按修改类型快速检查

```sh
python ops/dev.py check --type auto
python ops/dev.py check --type auto --base origin/main
python ops/dev.py check --type guide
python ops/dev.py check --type packs
python ops/dev.py check --type core --root ../vmc-dev --jdk /path/to/jdk25 --assets /path/to/authorized-jars
python ops/dev.py check --type extras --extra-modules guide-locale --root ../vmc-dev --jdk /path/to/jdk25 --assets /path/to/authorized-jars
```

auto 按当前 diff/未跟踪文件或与 --base 的差异选择组件，并行不代表全量回归；无变化时提示无变更。可以明确重复 --type 选择多项。日常无需 clean commit 或正式服环境，check 只在临时目录构建。网页和规则变动运行既有离线投影与链接检查；若规则快照已过期，应从审核过的实例或安全样例更新投影，不绕过检查。客户端包只验证清单/覆盖配置，不声称图形兼容。core 使用现行主构建和五项代表性测试；extras 可选择模块，无授权词库时只编译、明确不会生成可部署 JAR，TPGuard 如需可用 --progression-jar 指定已有审核产物。新增机制/权限/迁移还需要实际隔离测试。

首次运行后 Paper 会生成部分构建库。check 收集精确的锁定文件到开发目录 deps/；不会自动换不同版本或复制不在锁里的 JAR。剩余依赖通过 --assets 按合法来源取得。文档和网页检查不要求 Java 依赖。 

## 添加新插件或模组

1. **Paper 服务端插件**：确认 Paper 26.4.1 / Java25 支持及官方来源；记录 plugin.yml 的准确 name、version、硬依赖，文件名、SHA256、作者来源、许可边界，填入 server-lock.json。新增私有依赖必须先确认可访问且授权允许；需要参与 Java 构建才同时更新 build/dependencies.lock.json，工具会检查两份清单版本/哈希一致。添加安全的配置样例、默认权限/性能成本/互操作说明。用 --plugin 加入独立测试服，核查真实行为，再提出 PR。不提交第三方 JAR。
2. **Fabric 客户端模组**：只改 packs/client-packs-v2-lock.json 的同源版本、官方 URL、哈希、档位，更新审核过的发布构建 spec。运行 check --type packs，实测代表性客户端；服务端 Paper 不安装 Fabric mods。详见 [整合包重建说明](../packs/README-REBUILD.md)。
3. **新自定义插件**：源码放 plugins/ 并增加独立构建与锁条目，明确是否需要加入 release 组件；不将未经审查的实验 JAR 直接写进现有测试/正式服。保留 [协作约定](../CONTRIBUTING.md) 和 [受控发布流程](../docs/DEPLOY.md)。

## 重建和迁移边界

- 此开发工具提供 Paper 基础环境、按需插件及离线验证，不自动创建完整 VMC 玩法世界/固定 NPC、区域/启用签名、私有翻译授权资源或完整任务运行实例。
- 迁移现有正式服需要独立加密备份及获准的恢复流程；Fresh install 同玩法另需可移植初始化模板与隔离验收，不能用旧世界和账本做初始模板。
- 生产依赖为 Paper build81 Alpha，此锁用于复现当前版本，而不是推荐所有新服使用实验版本；升级需另做兼容评估，不能自动浮动。

### 本轮验证（2026-12-29）
已在授权环境使用本地确切 Paper 制品，setup-dev 选装 Chunky，23/23 编译依赖 SHA 核对成功；默认 loopback 25589 的独立 Paper 真正启动且 Chunky 已启用，随后正常 stop，临时测试目录清退。check 文档、工具语法、离线网页（18页/46项任务/1917科技）、三档整合包通过。拒绝非 loopback 配置的启动。没有启动完整 VMC 玩法或实际图形客户端、未访问正式服状态。Paper 官方下载元数据 SHA/大小核实；本次没有再次联网下载 Paper 制品。
新开同玩法服方向请看 [fresh profile 纲要](../docs/FRESH-SERVER-ROADMAP.md)。
