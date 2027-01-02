# LandClaim 4.0.2 原生领地界面汉化

上游 [LandClaimPlugin](https://github.com/synkfr/LandClaimPlugin)，[MIT 许可](https://github.com/synkfr/LandClaimPlugin/blob/master/LICENSE.md)，原作者 AyoSynk。固定 [4.0.2 官方发布](https://modrinth.com/project/PAlDTriF/version/myVqkpRB)。VMC 不分发原版或修订后的 JAR；应由合法获得的原版重建。

Java 原生设置窗口的一些标签没有读取菜单语言配置。补丁只调整 ClaimDialogs.class 中 31 条经过确认的显示字符串，覆盖领地设置概览、各开关两态与定位栏提示、重命名、进出标题和角色设置。原来已汉化的 YAML 菜单及语言文件不改动。领地名称、用户名和内置角色标识 Member/CoOwner、输入字段、按钮回调、权限、状态/枚举与保存逻辑不变。中文提示不意味着原插件支持中文领地名。

## 构建

Python 3.11+，无需 Java 编译或下载额外库：

    python patches/landclaim/dialog-overlay.py /path/to/LandClaimPlugin-4.0.2-original.jar /path/to/new-output/LandClaimPlugin-4.0.2.jar

输入必须与 manifest.json 中官方原版 SHA256 完全一致，输出必须是新文件。本工具对确切 CONSTANT_String 槽追加独立文本并重定向，不改共享 UTF8 或任何字节码。核验 JAR 仅一条 class 变化，保留其他条目和原有 LICENSE。新版本如上游已将文字接入语言配置，应优先使用原生配置；不强行沿用旧常量索引。

## 验收与发布

2027-01-01 候选：隔离、无外网 Paper 26.4.1-81 实际启停，合成非 OP 领地主人在真实原生 Dialog 构造过程中捕获显示组件，7 项通过：插件启用、设置中文和悬停提示、另一组开关状态/粒子模式、重命名、进出标题、角色设置、领地身份不变。测试源码位于 tests/LandDialogQA.java；仅限隔离空服的 127.0.0.1:25591、白名单、QA_ONLY 标记，plugin.yml 依赖 LandClaimPlugin，禁止作为线上插件加载。没有真人图形客户端操作，也没有执行实际存盘回调。

正式安装时需空服通知、冷备、停启；仅替换 LandClaimPlugin-4.0.2.jar 并保留原版回退。不得覆盖 PlayerData 或配置。实际发布通过后同步 dev/server-lock.json、build/dependencies.lock.json、dev/patch-inputs.json 中的原版下载项与 release/current.json；2027-01-02 已按空服批次正式发布，启动与实际插件哈希核对通过；原生图形客户端使用待观察。构建复现时按 manifest 核验实际输出，ZIP 封装若不同先核对唯一改动类，勿绕过锁。
