# 可选插件构建（TPGuard / GuideLocale / MechanicalLocale）

既有 `build/build.py` 继续负责 Progression 与 TPA bridge，本补充入口复用其 JDK25 / Python 3.11+ 约束、SHA 核对与编译器辅助函数，无新框架。仅操作新空目录；**不部署、不启动服务器、不修改任何正式配置或数据**。

## 1. 已验证的模块

| 构建选项 | 自有源码 | 依赖 | 产物文件名 |
|---|---|---|---|
| tp-guard | plugins/tp-guard/Camp.java、CampCouponBridge.java、CampState.java、Guard.java | TPHandler 2.2.0、LandClaim 4.0.2、维护版 Progression API | tp-guard.jar |
| guide-locale | locale/guide/GuideLocale.java + CommandHelp.java | Slimefun Legacy 4.1.86、实际 JEG 2.1.78 窄补丁、Paper；运行时还需 SlimefunLegacyTranslation 与 SlimeTinker | guide-locale.jar |
| mechanical-locale | locale/mechanical/MechanicalLocale.java | DefCoreLib 0.5.0、Paper，运行时版本检查 | mechanical-locale.jar |

公用依赖继续使用 `dependencies.lock.json`；新增两个精确依赖和模块私有资源哈希记录在 `optional-plugins.lock.json`，所有第三方 JAR 均按合法本地/上游渠道取得，**不纳入 Git**。原 JEG 同版本未修复包不可替代锁定的窄补丁制品。参见现有第三方许可/来源登记。

## 2. 常规构建命令

先构建 Progression，再按需要选取附加模块：

```sh
python3 build/build.py --jdk /path/to/jdk25 --deps /path/to/locked-deps --out /path/to/new-main-output --verify
python3 build/build-extras.py --jdk /path/to/jdk25 --deps /path/to/locked-deps --deps /path/to/optional-deps --out /path/to/new-extras-output --progression-jar /path/to/new-main-output/progression.jar --resource-jars /path/to/authorized-local-release-jars --verify
```

`--deps` 可重复（不存在歧义的各精确依赖按 SHA 检查），或使用 `--server-root /path/to/paper-install` 按锁中的布局只读依赖和私有参考资源。默认三模块均构建；可用 `--modules tp-guard` 等只构建所改模块。TPGuard 要求 `--progression-jar`，检查插件名和所需 API 类；应从维护源实际编译，不用替代的未知 Jar。

私有资源有两种输入：
- `--resource-jars` 指向有权持有的本地正式版 JAR 目录；脚本按完整 release SHA 及指定资源 SHA 读取，**不是复制整个 JAR 或向外读取**。
- `--private-resources` 指向有权持有的外部目录，布局是 `<module>/<filename>`，各资源 SHA 与锁一致。

没有授权资源时，Guide/Mechanical 打包在输出前拒绝；可用 `--modules guide-locale mechanical-locale --compile-only` 检查源码编译，不产生可被误部署的 JAR。TPGuard 没有私有词典依赖。可选 `--reference /path/to/authorized-local-release-jars` 按内部 ZIP 条目比对已发布制品；引用对象的整 JAR SHA 也须锁定。

输出 `optional-build-report.json` 记录源码数、类数、依赖/私有资源/制品 SHA、检查状态；**不记录字典原文**。构建 JAR 或资源内容不应提交 Git，保持仓库外新空目录。

## 3. 资料归属与维护规则

- GuideLocale 的 `static-text.json` 与 `fastmachines-search.json` 仍为有授权的锁定词库；`commands.json` 直接由 `guide/content/p3-commands.json` 打包生成。正式服务有同一公开清单时按修改时间读取，缺失或非法使用最后有效快照。运行时额外依赖 SlimefunLegacyTranslation 的 `locales/zh_cn.json`、`english.generated.json`、`reference.json`；本入口不生成/分发这些第三方及派生词典。
- MechanicalLocale 需要完整 213 行、5列的机械词典 `mechanical-zh.tsv`；内容按现有授权的本地资源锁入包，不复制到私库。未来新词表须核清许可，审查资源内容、格式和哈希，不能以空字典假装正式构建。
- 若要调试 locale 逻辑且资源许可/来源尚未核实，只使用 compile-only；该模式无 JAR，不宣称可加载。
- `--verify` 中 TPGuard 运行 CampState 边界/持久化 roundtrip 合成样本；Locale 包含 resource SHA 与结构验证；不进行真实 Paper 加载、玩家交互或第三方 UI 验收。改逻辑、依赖版本及资源格式时仍需代表性隔离运行，权限和原生交互边界按已有维护 SOP 处理。
- 原正式版与当前私有源码的逐条目证据见 docs/OPTIONAL-BUILD-VALIDATION.md。JAR 整体哈希受封装顺序/时间影响，不假定 bit-exact。
