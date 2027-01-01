# 依赖获取

[开发文档](README.md) · [安装与部署](../fresh/README.md)

版本锁位于 `dev/server-lock.json`、`build/dependencies.lock.json` 及 `build/optional-plugins.lock.json`。不要自行替换版本或绕过哈希校验。

## 查看与下载

```sh
python ops/dependencies.py --scope all
python ops/dependencies.py --scope all --out ../vmc-assets --download
```

自动下载项采用发布方公开地址，下载后核对文件 SHA256。已经存在的合法本地文件可通过 `--assets` 收集；缺失文件会显示对应来源和哈希，不使用近似版本或未经授权的镜像。`--require-all` 在存在缺项时返回非零。依赖目录不属于服务器实例，也不进入 Git。

`--scope` 支持 `server`（运行插件与 Paper）、`core`、`guide-locale`、`mechanical-locale`、`tp-guard`、`patches` 或 `all`。如果已构建 Progression，可使用 `--has-progression` 缩小 TPGuard 依赖范围。Java 构建库可通过独立 Paper 开发实例首次启动生成，再将其 `server` 目录作为 `--assets`。21种未修改外部插件已有匹配的发布方下载地址；另有三个修改上游的插件需按下文从原版构建。完整汉化仍需要授权词库。

## 构建修改过的上游插件

下载补丁输入后，执行以下命令（已有 Paper 库的目录可以追加 `--assets`）：

```sh
python ops/dependencies.py --scope patches --out ../vmc-assets --download
python patches/jeg/build-patch.py --original ../vmc-assets/SF_JustEnoughGuide2.1.78-original.jar --deps ../vmc-assets --jdk /path/to/jdk25 --out ../vmc-assets/SF_JustEnoughGuide2.1.78.jar
python patches/xapocalypse/build-patch.py --original ../vmc-assets/xApocalypse-1.8.0.jar --deps ../vmc-assets --jdk /path/to/jdk25 --out ../vmc-assets/xApocalypse-1.8.0-volcano.jar
python patches/landclaim/dialog-overlay.py ../vmc-assets/LandClaimPlugin-4.0.2-original.jar ../vmc-assets/LandClaimPlugin-4.0.2.jar
```

如缺少 Paper API 等库，先按[开发文档](README.md)初始化并启动空的 Paper 测试服，将测试服 `server` 目录提供给依赖工具。构建按原版 SHA 与变更内容核对，不能用原版冒充修订后的制品。

## 按模块验证

```sh
python ops/dev.py check --type rules --type fresh --type guide
python ops/dev.py check --type pure --jdk /path/to/jdk25
python ops/dev.py check --type extras --extra-modules mechanical-locale --jdk /path/to/jdk25 --assets ../vmc-assets
python ops/dev.py check --type core --jdk /path/to/jdk25 --assets ../vmc-assets
```

前两项无需插件 JAR 或游戏存档。Java 附属模块只需自身公共库及其明确依赖；无授权词库时仅编译，不打包。全核心插件构建仍需完整核心依赖。所有检查使用临时构建目录，无需先创建测试服。

## 特殊输入

- Slimefun Legacy 系列由锁定的官方发行版下载。SlimeTinker 从发布方的固定合集提取单个 JAR，分别校验压缩包和成员文件。
- JEG 应先获得[原版 2.1.78](https://github.com/wickidcow/SF_JustEnoughGuide/releases)，再按[补丁构建说明](../patches/jeg/README-zh.md)重建当前窄补丁。
- xApocalypse 使用 [GPL-3.0-only 上游 1.8.0](https://modrinth.com/plugin/xapocalypse/version/1.8.0) 的本服 Frost 衍生制品。原版不能直接代替现有锁；详见 [Frost 补丁构建](../patches/xapocalypse/README.md)。
- LandClaimPlugin 使用固定官方 4.0.2 制品，通过[显示汉化窄补丁](../patches/landclaim/README.md)生成；不改变行为、权限或领地数据。
- Multiverse-Core 5.9.0 使用 [官方 Maven](https://mvplugins.org/core/developers/developer-api-starter/) 的固定发布制品（锁中记录完整 URL、SHA256 和大小）；不随源码分发。
- NobleSteeds 从[发布方 2.0.0](https://hangar.papermc.io/Rismr1/NobleSteeds/versions/2.0.0/) 自动获取。
- 汉化插件私有资源及 SlimefunLegacyTranslation 词库仍依赖合法输入，见[汉化构建说明](../build/OPTIONAL-PLUGINS.md)。

GitHub PR 的 Checks 工作流只运行公开、离线可复现的验证，不需要私有资源、服务器密钥、真实数据或自动部署权限。完整依赖编译及真实玩法测试由贡献者和维护者按改动类型执行。

## 验证记录

2026-12-29：21种未修改插件的发布方文件指纹与当前版本锁一致（含 SlimeTinker 合集单文件）。实际在 Windows JDK25.0.3 使用上述入口复建 JEG 与 Frost，两个输出 JAR 均与当前版本锁 SHA256 完全一致；机械汉化模块仅12项所需编译依赖即可独立通过。纯 Java 三项代表性规则测试、规则配置、初始章目录、离线指南及客户端包元数据检查通过。未进行完整线上玩法验证。
