# JEG Legacy 2.1.78 P4 窄修候选

## 边界
- 目前发布锁定的 JEG 是 2.1.78-P4 窄补丁，本目录维护其源码构建方式。升级时优先查看 Legacy 官方是否已修复，若已修复移除补丁。
- 原版 SHA256 4a82fc85365c140283a98ebeb89ae3ae41ad563f7f2728acffeddfb358eaed8d。
- 候选 SHA256 9e679dc7097ed971b210452735e2d0c878d7f8f45b26106102f18f6726c4d6f9。
- 只变化 RecipeCompletionUtils.class 与 plugin.yml 版本；未修改物品 ID、注册、配方、语言词库、研究权限。
- 仅对精确 2.1.78 / 2.1.78-p4-fix 适配 GuideLocale 守卫；其他版本仍拒绝。核对新官方版本时先审源码小差异，再决定重新应用补丁或移除，不直接放宽版本。

## 构建

原版由发布方 [v2.1.78](https://github.com/wickidcow/SF_JustEnoughGuide/releases/tag/v2.1.78) 获取，补丁源码及原版校验值见 `manifest.json`。

```sh
python ops/dependencies.py --scope patches --out ../vmc-assets --download
python patches/jeg/build-patch.py --original ../vmc-assets/SF_JustEnoughGuide2.1.78-original.jar --deps ../vmc-assets --jdk /path/to/jdk25 --out ../SF_JustEnoughGuide2.1.78.jar
```

若缺少 Paper API 等库，可从独立开发实例的 `libraries/` 收集。构建只应用现有补丁并核对两处变化与原参考制品。候选 ZIP 哈希若不同，需要审查后才更新本地锁；不自动更新正式服。

## 重建记录（2026-12-29）

使用独立 Windows JDK25.0.3 构建，候选 SHA256 与现行版本锁逐字节一致：`9e679dc7097ed971b210452735e2d0c878d7f8f45b26106102f18f6726c4d6f9`。

## 实测记录 (2026-12-28)
- 2.1.79 原版同样 NPE；上游2.3.3填充/合成通过但现有中文搜索API不兼容。
- 第一窄修消除 BlockMenu null NPE，暴露有序空槽 NoSuchElementException，后续同类修正按格位计算，排除无模板、容量不足。
- 纯逻辑回归8/8；非OP实际发射器淘金盘填充 5圆石+1碗，余额5圆石+1碗；真合成产物原生 PDC GOLD_PAN。
- 非OP无圆石仅1碗时明确提示材料不足，发射器空、碗仍1。
- 非OP实际电动铸锭机：研究未解锁，界面锁定且铜粉4未取；解锁后真实 BlockMenu input slot19铜粉1、背包余3。
- `/sfzh Gold Pan`、`/sfzh 淘金盘`、`/sfzh GOLD_PAN` 分别实测能返回真实物品；过快连续调用原有1秒冷却，独立ID查询正常。
- 领地/附近容器保护实测另行记录，若原生保护未识别 LandClaim，不得声称该边界已通过。
- 保留 QA JS 与实际客户端日志。生产未停服、原JAR哈希未变。

## 回滚
候选上线前保留原 JEG 及旧 GuideLocale 文件。异常时正常停服，恢复这两个精确旧文件，再启动并核验查询及库存。无需修改配置、玩家物品或研究数据。

