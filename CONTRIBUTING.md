# 协作约定

本项目是朋友共同维护的 Minecraft Paper 服务器源码与配置模板，**仓库不是正式运行实例**。先看 [README](README.md) 的功能索引、[维护纲要](docs/MAINTENANCE-ROADMAP-20261229.md) 和 [实施状态](docs/IMPLEMENTATION-STATUS.md)。

## 一次正常改动

1. 本地 clone 仓库，保持 main 干净，`git pull --ff-only origin main`，然后 `git switch -c feature/简短主题`。
2. 按功能目录修改，一次 PR 聚焦同一主题。优先用现有配置、模板和模块，不重复编写已经存在的算法。
3. 先按 [本地开发与隔离测试](dev/README.md) 初始化环境；使用 `python ops/dev.py check --type auto --base origin/main` 按改动选测。本地校验：规则或数值只选对应验证；代码构建及一条代表性成功/失败路径；网页用离线示例；版本或依赖变更才做隔离真实运行。详见 [维护 SOP](docs/MAINTENANCE-SOP.md)。
4. push 功能分支，在 GitHub 提交 PR。由另一名维护者审核并合并；不要直接改 main 或强推，若套餐支持可开启分支保护。
5. 合并不是正式服发布。服务器维护者按 [发布流程](docs/DEPLOY.md) 同步、预构建并确认发布窗口，才安装。

新服与现行服共享玩法源；若改变新服静态配置、章节奖励或规则，更新 `fresh/` 对应模板并运行 `python fresh/profile_check.py`（有意调整时先审查，再 `--refresh`）。详见 [新服开发说明](fresh/README.md)。无需每次启动全部插件或重测16章。

## 提交模板（PR 描述）
- 玩家可感知的变化、为什么改：
- 改动模块 / 是否涉及旧章节、权益、玩家进度和权限：
- 使用的验证命令与结果（未验证的部分）：
- 是否需要网页同源更新、配置迁移、服务重启、回退办法：

## 共同维护的边界
- 个人 GitHub 账户及专用 SSH 密钥分开；不共享服务器 Deploy Key/private key，不通过 PR 放入凭据。
- 仓库不保存生产实例、完整冷备、玩家账本、私有反馈、世界、真实玩家及实例专属 NPC 绑定及第三方未确认授权二进制。若需要私有输入，通过受控本地路径注入，不提交仓库。
- 改动任务/活动只能按冻结机制处理未开始实例；历史结算与领取数据不能因配置重定价。修改奖励时优先复用 [可运行示例](examples/rewards-activities/README.md)。
- 改动玩家可见机制，要同时检查规则投影、指南和指令入口，避免两套规则。新增可复用成果写 [模块索引](docs/REUSABLE-MODULES.md)；无需复制大量过程日志。
- 允许维护者借助自动化检查，不允许自动部署未经明确批准的代码；生产登录权限单独分配，不因 GitHub 协作者身份自动取得。
