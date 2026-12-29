# GuideLocale 构建入口

当前维护源对应 GuideLocale 1.1.8（含 FastMachines 搜索补强和 CommandHelp）。
使用 [统一附加插件构建说明](../../build/OPTIONAL-PLUGINS.md)；不要沿用历史 1.1.7 单文件构建方法。

当前正式词典/命令资源保持本地授权来源，按 `build/optional-plugins.lock.json` 校验。仓库中的旧命令列表不是本构建的默认打包输入。无私有资源可使用 compile-only 检查，禁止生成伪造可部署词典包。

与完整 SlimefunLegacyTranslation 本体、第三方派生词库、JEG 原始制品的分发授权分开审查。
