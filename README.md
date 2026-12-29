# VMC | Volcano 末世服维护源码

Minecraft Paper 26.4.1 / Java 25 的小型亲友服维护仓库。支持按新服模板重建从第1章开始的同玩法候选实例。这里保存游戏规则、自有插件、指南、汉化工具、三档客户端包构建与维护文档。

**这不是正在运行的服务器。** 源码基线已脱敏，实际实例需单独配置；未授权词库、第三方二进制、世界、玩家账本、秘密和冷备不入库。新服需按快速部署指南提供授权依赖；禁止用仓库覆盖已有玩家进度。

## 从第1章快速开服

先看 [快速部署](fresh/README.md)，准备 JDK 25、授权插件及汉化输入，在仓库根目录执行 `python fresh/setup.py --out /path/new --assets /path/authorized-jars --jdk /path/jdk25 --locale-dir /path/authorized-translation --accept-eula`。默认仅监听本机，初始化全新世界和空账本。实际核心首次启动已验收，完整玩家通关未验收；详见 [验收边界](fresh/VALIDATION.md)。

## 我要做什么？

| 任务 | 从这里开始 |
|---|---|
| 参与协作、提交功能改动 | [协作约定 CONTRIBUTING](CONTRIBUTING.md) · [本地开发和隔离测试](dev/README.md) |
| 修改世界任务、活动、奖励、难度 | [rules](rules/) · [可运行奖励活动示例](examples/rewards-activities/README.md) |
| 修改自定义插件 | [plugins](plugins/) · [Java 构建说明](build/README.md) · [可选插件](build/OPTIONAL-PLUGINS.md) |
| 更新玩家指南、指令与网页 | [guide](guide/) · [指南构建](guide/README.md) |
| 补充中文显示与上游补丁 | [locale](locale/) · [patches](patches/) · [第三方许可](docs/THIRD-PARTY.md) |
| 更新客户端整合包 | [packs](packs/) · [三档包重建](packs/README-REBUILD.md) |
| 同步服务器、候选构建、发布/回退 | [发布流程](docs/DEPLOY.md) · [ops](ops/) |
| 新维护者了解原有系统 | [可复用模块索引](docs/REUSABLE-MODULES.md) · [维护 SOP](docs/MAINTENANCE-SOP.md) |
| 更换服务器、从第1章新开同玩法服 | [新服快速部署](fresh/README.md) · [发行源纲要](docs/FRESH-SERVER-ROADMAP.md) |
| 核对当前成果和待办 | [实施状态](docs/IMPLEMENTATION-STATUS.md) · [长期纲要](docs/MAINTENANCE-ROADMAP-20261229.md) |

## 快速验证（无需连接正式服）

Python 3.11/3.12：先 `python -m pip install -r dev/requirements.txt`，在仓库根目录运行

    python3 guide/build.py --demo
    python3 ops/dev.py check --type guide

离线示范约18页、46项任务、1917项科技；默认输出 build-output/guide-demo/public。没有实际进度、玩家反馈或第三方资产，也不提供虚假下载。其他组件请按上面的构建入口选择性验证，无需每次全套重测。

## 审核到发布

    python3 ops/maintain.py sync --check
    python3 ops/maintain.py sync
    python3 ops/maintain.py prepare-release --component guide-demo --out /path/to/new-candidate

同步只修改维护源码，候选生成与线上部署分离。正式发布需独立实例和版本-specific driver，经明确批准后执行；详见 [DEPLOY](docs/DEPLOY.md)。

## 当前基线与维护依据

- [源文件清单和 SHA](docs/SOURCE-MANIFEST.json)：经过审核的初始导入与维护扩展，不是玩家数据。
- [10:40正式版制品映射](release/baseline.json)：真实制品哈希；脱敏候选不可直接覆盖线上。
- [核心构建证据](docs/BUILD-VALIDATION.md)、[可选插件验证](docs/OPTIONAL-BUILD-VALIDATION.md)、[备份清单](docs/BACKUP-MANIFEST.md)。
- [导入与安全边界](docs/BASELINE-IMPORT.md)：实际实例私有覆盖及许可证限制；原始生产恢复点独立保留。

开发者可通过 [setup-dev、check 和 dev-server](dev/README.md) 创建本机隔离测试服、按改动类型校验、登记新 Paper 插件或 Fabric 客户端模组。
