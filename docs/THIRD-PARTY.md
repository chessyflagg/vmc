# 授权及外部依赖边界
VMC 自有代码由项目维护者决定采用 [GPL-3.0-only](../LICENSE)。本许可证仅适用于项目有权授权的内容；第三方插件、上游衍生代码、素材和词库保留各自许可。仓库公开不改变第三方作品的授权范围。
Paper、Slimefun Legacy、TPHandler、LandClaim、Quests、FancyNpcs 等依赖由管理员从已授权安装或官方源取得，不提交第三方 JAR。构建锁记录版本、来源、校验值。
patches/jeg/ 上游 SF_JustEnoughGuide v2.1.78 源材料和修改按 GPL-3.0-only；保留其 NOTICE、GPL-3.0.txt 和原版权声明。此声明不把其他项目代码改授 GPL。
guide 目录的科技索引为插件名称、中文/英文名称和物品 ID 等事实性索引，客户端锁为官方链接及文件校验值。
Slimefun 全量译文、第三方物品原文/lore 混合词表、SFT overlay、机械完整词表的来源与授权暂不能逐条证明，留在私有归档，不推送；仅保留自定义桥及自编命令。确认来源/许可后分批补入。
xApocalypse 1.8.0 的上游 [GitHub](https://github.com/xdele1edmc14/xApocalypse) 与 [Modrinth](https://modrinth.com/plugin/xapocalypse/version/1.8.0) 均标注 GPL-3.0，Frost 窄补丁源码见 `patches/xapocalypse/`，按 GPL-3.0-only 保留来源、许可与改动记录；不分发上游或候选 JAR。Def9a2a4 的插件存在非商业使用限制，请遵循各自发布页，VMC 不重新分发其二进制及资源。皮肤图片、模型、整合包制品不在初始基线。

Multiverse-Core 5.9.0：[官方项目](https://github.com/Multiverse/Multiverse-Core)（BSD-3-Clause）及 [Maven](https://mvplugins.org/core/developers/developer-api-starter/)；运行插件与编译依赖采用相同锁定制品，不分发上游 JAR。

LandClaimPlugin 4.0.2 的 [上游项目](https://github.com/synkfr/LandClaimPlugin) 标注 MIT；[原生领地界面候选补丁](../patches/landclaim/README.md) 仅维护显示文字，JAR 保留上游及其附带许可，不分发二进制。
