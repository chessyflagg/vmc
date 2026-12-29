# VMC

Volcano 末世服的服务端源码、配置及维护工具。基于 Minecraft Java Edition 26.4.1、Paper 和 Java 25，包含四个时代、16 章世界任务、Slimefun 科技、末世生存机制及配套玩家指南。

## 使用文档

- [安装与部署](fresh/README.md)：创建新的游戏服务器，初始进度为第一章。
- [开发环境](dev/README.md)：本地运行、构建插件与测试。
- [依赖获取](dev/DEPENDENCIES.md)：固定版本下载与补丁构建。
- [贡献指南](CONTRIBUTING.md)：提交修改、代码审查及合并流程。
- [版本发布与更新](docs/DEPLOY.md)：将审核后的变更应用到已有服务器。

## 目录结构

| 目录 | 内容 |
| --- | --- |
| [`fresh/`](fresh/) | 新服配置、世界初始化与部署工具 |
| [`rules/`](rules/) | 任务、活动、奖励及玩法规则 |
| [`plugins/`](plugins/) | 自定义服务端插件 |
| [`build/`](build/) | 插件构建及依赖清单 |
| [`locale/`](locale/) · [`patches/`](patches/) | 汉化工具及上游补丁 |
| [`guide/`](guide/) | 玩家指南网站 |
| [`packs/`](packs/) | Fabric 客户端整合包 |
| [`dev/`](dev/) · [`ops/`](ops/) | 开发、测试与维护工具 |
| [`examples/`](examples/) | 可运行的奖励和活动示例 |
| [`docs/`](docs/) | 技术文档及维护记录 |

## 本地预览指南

安装 Python 3.11 或 3.12 后，在仓库根目录运行：

```sh
python -m pip install -r dev/requirements.txt
python guide/build.py --demo
```

页面位于 `build-output/guide-demo/public/`，使用示例数据，不连接游戏服务器。其他组件的构建和测试参见[开发文档](dev/README.md)。

## 维护参考

- [模块说明](docs/REUSABLE-MODULES.md) · [维护手册](docs/MAINTENANCE-SOP.md) · [实施记录](docs/IMPLEMENTATION-STATUS.md)
- [备份与恢复](docs/BACKUP-MANIFEST.md) · [第三方许可](docs/THIRD-PARTY.md) · [源码清单](docs/SOURCE-MANIFEST.json)
- [版本基线](release/baseline.json) · [新服验证记录](fresh/VALIDATION.md) · [新服初始化设计](docs/FRESH-SERVER-ROADMAP.md)
- [核心插件构建记录](docs/BUILD-VALIDATION.md) · [其他插件构建记录](docs/OPTIONAL-BUILD-VALIDATION.md) · [源码导入说明](docs/BASELINE-IMPORT.md) · [维护规划](docs/MAINTENANCE-ROADMAP-20261229.md)

仓库不包含线上世界、玩家数据、凭据、未获授权的第三方 JAR 和词库。安装时需准备相应依赖；更新已有服务器请按发布文档执行，不要直接覆盖运行目录。

## 许可证

VMC 自有代码采用 [GNU General Public License v3.0（GPL-3.0-only）](LICENSE)。第三方项目、上游补丁和资源保留各自原有授权，参见 [第三方许可](docs/THIRD-PARTY.md)。
