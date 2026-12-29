# 附加插件：2026-12-29 私有正式版源码重建证据

## 源码追溯
第一批维护包保留的 TPGuard 仍是 1.1.0、GuideLocale 是 1.1.7 的部分旧文件。未将旧版当作当前。重新定位同一已授权服务器已有的维护源码，不逆向、不补写未知逻辑：
- TPGuard 的现行 Camp.java、CampCouponBridge.java、plugin.yml 取自已存 nickname-source 维护快照；Guard.java、CampState.java 和 CampStateTest 未发生源替换。恢复营地权益事务（需 Progression API）。
- GuideLocale.java 取自既存 `P4-maintained-source-37dba49.zip` 的 guide-locale/src，SHA256 `77e8ceea2d1ac39fdfaf8b032b376d4b04b474df27d6f625b4c2b15d62c0413c`，实际包含 FastMachines 专用搜索映射。CommandHelp.java/plugin.yml 取自后续 nickname-source 当前版本，修复归档旧版漂移。
- MechanicalLocale.java 与现行候选一致，未替换。
- 六个源替换文件均经过 URL/IP、绝对路径、UUID、凭据、已知实例端点和硬编码玩家/世界查找的模式审查，无命中；当前源码的原始实现未改写。词典、机械资源、私有制品均不随此次源码入库。

## 构建结果
Microsoft OpenJDK 25.0.3+9-LTS，javac 25.0.3，使用已有哈希锁定的依赖及获授权本地参考 Jar；无新增下载、无运行服修改。先构建三个适配器；在发现 Guide 旧源差3个class后定位现存新源、仅针对 Guide 模块重建。其他两个不重复编译。实际使用 JDK25 先前干净重建的 Progression Jar（SHA256 `b7742f2e31d098e31477d28d33c6cd3bf1ccfa2e2678a26cb0930363abb0162d`，见 BUILD-VALIDATION.md）。

| 模块 | 自有 Java / class | 当前正式 JAR SHA256 | 新干净构建 SHA256 | 非目录 ZIP entry 比较 |
|---|---|---|---|---|
| TPGuard 1.2.0 | 4 / 5 | `fb29615082dd01f2e0eb8aaf64f69d4c773a7888f80c6c51ba9e26079a202d57` | `816fa6b5883f9cb4f8c745c119dbc91152154ee3c70eece38679123facb8bc3a` | 无缺少、无额外、无内容差异 |
| GuideLocale 1.1.8 | 2 / 10 | `f4a038b26a8eeb3c151c29d5629bdd6311aef2ca2173cd877ddd61fa34f14682` | `56bcfdcd93700823818143d4ed7b6db81bb056c8e19741e44db9d495e18870ee` | 无缺少、无额外、无内容差异 |
| MechanicalLocale 1.0.3 | 1 / 2 | `c99b0ab3b3cd259b3ea31187f1ef9a9d5cebc49377ca46cd361c7bac6cf65eaf` | `5ff3f6c209c83549e53537487453d5250cbe7466118c489dce6657d5fd77a596` | 无缺少、无额外、无内容差异 |

全部非目录 JAR entry 内容 SHA 一致，包括 Java class、plugin.yml、已锁定本地私有资源及 META-INF/MANIFEST.MF。整体制品 SHA 不同，不能声称 bit-exact。编译输出含既有 deprecated API 提示。

## 最小验收

- CampStateTest 实际通过：5次免费边界、营地同块判定、不同世界、300秒冷却边界、状态串 roundtrip、非法状态拒绝。
- Guide 私有资源 HASH + 结构检查通过：commands 143 条、fastmachines 19 条、static-text 8个字段；Mechanical TSV 213 行、5列、ID 无重复且匹配允许命名空间。
- 缺授权资源打包模式：实际非零退出，未创建输出。
- compile-only MechanicalLocale：实际成功编译 2 classes，无 JAR。
- 此次不进行 Paper 加载及真实UI/非OP玩家交互；仅证实维护源、依赖、已授权资源可重建现有发布内容。后续调整需对改动路径单独隔离验收。

附加适配器的独立源码并不自动授予第三方词典/插件分发权。实际玩家界面的汉化仍依赖原生组件的版本、权限、数据及私有 SlimefunLegacyTranslation 外部资源。本工作既不替换生产 JAR，也不将任何私有资料放进 Git；后续公开复用须另审许可。
