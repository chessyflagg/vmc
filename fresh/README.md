# VMC 同玩法新服：服主快速部署

当前目标：从全新世界、零玩家、零贡献、第1章开始，使用与末世服一致的自有玩法、16章静态目录、规则及已批准的奖励体系，而不是恢复正式服历史。现行正式服的世界、真实进度、账号、账本、私有反馈和凭据永远不从 GitHub 初始化。

**当前验收状态**：静态50项配置/目录、无玩家场景生成、16章规则指纹、空态首章初始化、实际隔离 Paper 首启均有证据；第1章开放、后15章锁定、P4完整档位从第4章生效、即时TPA初始化。未重新逐项验收16章或实际非OP客户端完成任务，不承诺所有后期场景已真实通关。此为可开局的发行候选，不是当前正式服的新上线版本。

## 服主准备

1. 克隆 [vmc](https://github.com/chessyflagg/vmc) 仓库，安装 Java **JDK 25**、Python 3.11/3.12 和 Git。
2. `python -m pip install -r dev/requirements.txt`（建议在自己的虚拟环境中）。
3. 准备 [服务端依赖锁](../dev/server-lock.json) 列出的第三方插件的精确版本、SHA。这些是授权本地 JAR，不在 Git 中。来源未验证或许可限制的插件必须由服主从合法渠道提供，不自动用其他版本替换。Paper 26.4.1 build81 官方 URL/SHA 已锁定，可自动下载，已有相同 Paper.jar 则直接使用。
4. 若有自有插件维护候选（以前由构建入口生成的 candidate-manifest.json），可以用它，否则缺少的 5 个自有插件会从仓库构建（核心强制使用当前修复版）。译文和第三方资源不捆绑：完整 Slimefun 中文词库需授权 `--locale-dir`，Guide/Mechanical 自有插件缺失时，提供已授权 `--private-resources` 或 `--resource-jars`（参见 [可选插件构建](../build/OPTIONAL-PLUGINS.md)）。没有许可输入不会伪装为全量汉化。
5. 阅读 [Minecraft EULA](https://aka.ms/MinecraftEULA)，同意才执行 --accept-eula。

## 一次初始化 / 启动

在仓库根目录运行（替换路径）：

```sh
python fresh/setup.py --out /path/to/new-vmc-instance --assets /path/to/authorized-jars --jdk /path/to/jdk25 --locale-dir /path/to/authorized-translation --accept-eula
```

如果前面已经构建了自有插件，增加 `--candidate-manifest /path/to/candidate/candidate-manifest.json`；`--assets` 可重复给出平铺 JAR 目录或已授权的 Paper 依赖布局。如果用新目录来源构建汉化桥，再加 `--private-resources` 或 `--resource-jars`。

自动化顺序：静态模板 → 获取/验证 Paper 和依赖 → 在临时本机端口生成固定新种子场景（不载入玩法插件）→ 从源码构建所缺自有插件 → 原生迁移机制生成零历史C1账本 → 验证激活 → 提示启动。输入不足会指出缺项，不写入真实实例、不自动打开网络。失败请看报错并从新目录重试，现有目录不会覆盖。

启动（在生成的实例目录）：

```sh
java -Xms2G -Xmx4G -jar paper.jar --nogui
```

用用户已安装的 JDK25 java，默认绑定 127.0.0.1:25565，玩家连本机；需要其它新服端口时，初始化使用 `--port 25593` 等（不可用QA端口25579）。服务端默认正版验证，如果确需离线亲友服必须明确使用 `--offline-auth`，另配置身份安全/访问限制。本地验证成功后按自己的网络环境设置服务器监听地址、防火墙、授权、语音和地图入口；地图默认不自动启用外部下载/Web服务，语音默认 loopback，按实际需求配置。不要复制原服网络配置或接入原有FRP规则。服务器不随 Git 更新自行重启。

首启在控制台输入 `wq status`，确认时代1、0/16章完成、第1章开放，后续章节锁定，检查日志 SEASON_ACTIVE 和 TPA_COUPON_INSTANT_READY。使用未给OP的新玩家自己验证手册、NPC、领取任务、完成目标和奖励；遇问题保留新服日志和具体复现，不能把首启日志等同于所有玩法全链路验收。任意新服的随机世界不保证坐标成立：当前初始化用固定新种子、地标平台、最小营地、固定 NPC 模板、区域标识与可通航水域，**不复制玩家地图，也不承诺复现旧地图建筑外观**。

## 开发/协作与持续同步

- 平时开发者使用 [dev](../dev/README.md) 轻量测试环境；修改首启场景或依赖才跑完整的新世界初始化。
- `python ops/dev.py check --type auto --base origin/main` 选测变更；`python fresh/profile_check.py` 核对新服静态文件清单、批准奖池与网页对应关系。规则内容经过审查后运行 `python fresh/profile_check.py --refresh` 更新静态文件 SHA（新奖励目录/版本绑定须显式审查，不自动改批准 pin）。改动现有规则和源码时，同一个 PR 更新本 profile 的共享输入及新增静态模板。
- 现行服务器使用同一套获批机制和合并源码；上线需按 [DEPLOY](../docs/DEPLOY.md) 开已审核的增量版本，保留已开启章节/活动的冻结快照、已到账本和贡献分。新服使用更新后的默认模板，老服只应用允许变更的部分；禁止重新执行 setup 或覆盖世界。当前为新服专属适配候选，现行正式服并未切换新构建。
- 3个客户端整合包由 [packs](../packs/README-REBUILD.md) 重建；玩家原版可进服。独立指南 [guide](../guide/README.md) 可按真实实例生成，需合法主题皮肤等可选展示资产和必要第三方资源，缺省可访问离线演示，不伪造下载。
- 要迁移现有服而非开新服，使用维护者独立加密备份，保留玩家账本/世界并按 [备份与回退](../docs/BACKUP-MANIFEST.md) 核对。

验证限制见 [fresh 验收记录](VALIDATION.md) 与 [新服纲要](../docs/FRESH-SERVER-ROADMAP.md)。目前支持固定新种子场景首启；任意随机地图自动布点和全新图形联测不作为此阶段的必需工作。
