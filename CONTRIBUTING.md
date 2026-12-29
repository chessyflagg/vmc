# 贡献指南

[返回项目首页](README.md) · [开发文档](dev/README.md) · [版本发布](docs/DEPLOY.md)

## 提交流程

1. 外部贡献者在 GitHub Fork 本项目，克隆自己的 Fork；有写入权限的协作者可直接克隆原仓库。更新 `main` 后创建功能分支：

   ```sh
   git pull --ff-only origin main
   git switch -c feature/your-change
   ```

2. 按目录修改源码或配置。任务规则、奖励和玩家指南应保持一致；修改适用的新服规则时，同时更新 `fresh/`。
3. 按改动范围执行检查：

   ```sh
   python ops/dev.py check --type auto --base origin/main
   ```

   仅需公开环境的检查也会由 GitHub PR 自动运行。需要完整插件编译的改动按 [依赖获取](dev/DEPENDENCIES.md) 准备材料。新增玩法、权限或数据迁移时，使用独立测试服验证代表性路径。新服配置改动运行 `python fresh/profile_check.py`；确认静态文件变更后可使用 `--refresh`。
4. 推送功能分支至自己的 Fork 或原仓库，创建指向 VMC `main` 的 Pull Request，由另一位维护者审核合并。不要强推或覆盖其他协作者的工作。
5. 合并到 `main` 不会自动更新游戏服务器。由服务器维护者按照[发布文档](docs/DEPLOY.md)安排上线。

## PR 说明

- 修改内容及原因
- 涉及的模块、玩法规则及权限
- 验证方法、结果和已知限制
- 如需修改线上配置、迁移数据或重启，说明更新和回退方式

## 维护约定

- 不提交服务器凭据、玩家数据、世界存档、未授权第三方 JAR 或词库。
- 任务与奖励变更应保留已开启章节的规则快照和历史结算。修改时可参考[奖励和活动示例](examples/rewards-activities/README.md)。
- 维护者各自使用 GitHub 账户和 SSH 密钥，服务器部署密钥不共享。
- 代码审查与生产环境权限分开管理。

更多模块说明见[维护手册](docs/MAINTENANCE-SOP.md)和[模块索引](docs/REUSABLE-MODULES.md)。

## 许可证

提交自有代码时，请确认你有权按本项目的 [GPL-3.0-only](LICENSE) 许可证提供贡献。第三方源码和资源必须保留原始版权及许可，不因提交 PR 而改变。
