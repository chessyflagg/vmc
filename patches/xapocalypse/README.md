# xApocalypse Frost 补丁

上游：[xdele1edmc14/xApocalypse](https://github.com/xdele1edmc14/xApocalypse)，[1.8.0 官方发布](https://modrinth.com/plugin/xapocalypse/version/1.8.0)，GPL-3.0-only。补丁源码仅改动血月期间冻尸生成和归类，不改变其他怪物规则。许可参见 [GPL-3.0](../jeg/GPL-3.0.txt)。不包含上游 JAR 或任何玩家数据。

```sh
python ops/dependencies.py --scope patches --out ../vmc-assets --download
python patches/xapocalypse/build-patch.py --original ../vmc-assets/xApocalypse-1.8.0.jar --deps ../vmc-assets --jdk /path/to/jdk25 --out ../xApocalypse-1.8.0-volcano.jar
```

缺少 Paper API 等库时，先运行独立 Paper 开发实例，并通过依赖收集工具补齐。输出仅为候选 JAR，比较3个改动类的 SHA256，其他 JAR 条目与原版一致。若 ZIP 容器哈希不同，先审查字节内容，再明确更新本地构建锁；不自动改变生产锁。原版或未经核对的新版本不能直接替换现有补丁。

2026-12-29 在 Windows JDK25.0.3 使用公开原版和锁定依赖重建成功，三处修改类及全部 JAR 条目与当前参考一致，最终 SHA256 `2635c001f6058a2617b71aad6dfe1b3117050219f53a83824c9e02a15ba72b0a`。

## 中文怪物名牌（候选）
从上述已验证的 Frost 补丁 JAR 构建：`python patches/xapocalypse/name-overlay.py ../xApocalypse-1.8.0-volcano.jar ../xApocalypse-1.8.0-volcano-names.jar`。只修改 14 个显示常量，不改变职业、技能或字节码。输入与输出哈希见 name-overlay-manifest.json。2026-12-31 已在正式服发布并同步生产及开发依赖锁；JEG 历史补丁的构建证据仍保留其原始依赖哈希。
