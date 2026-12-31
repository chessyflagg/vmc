# R07 三档客户端整合包：当前发布重建入口

本工具重建现有 v2/v2.3 .mrpack 的索引与文本覆盖项，不是新版发行审批或兼容性实测。无需联网、无需本地第三方模组，也不下载、内嵌或再次分发 JAR、材质包、光影包。当前指南实际入口：轻量 v2、标准 v2、沉浸 v2.3（旧 v1/v2/v2.2 保留历史，不覆盖）。

## 用法

仓库根，Python 3.11+，仅标准库：

    python3 -B packs/build_packs.py --out /path/to/new-empty-output

需要与已批准参考档比对时：

    python3 -B packs/build_packs.py --out /path/to/new-empty-output --reference-dir /path/to/approved-mrpacks

输出在仓库外独立新空目录。参考目录仅只读，校验原始 ZIP SHA，再逐条比较索引和覆盖项字节。输出三份候选 .mrpack、build-report.json、SHA256SUMS.rebuilt.txt（不是正式部署的 SHA 文件）；不能直接覆盖原正式下载，因为封装 SHA 不同。

## 数据源与配置

- client-packs-v2-lock.json：唯一依赖元数据，基线+level≤档位的模块；网址、SHA1/SHA512、版本、大小不抄成第二份锁。
- rebuild-release-v2.json：包标题、摘要、README替换项、动态光档位及17个审核内容成员的SHA；防历史候选脚本复写现行版。
- overrides-templates/：7份公开文本/配置模板，共用README、LambDynamicLights、Xaero小地图/世界地图、options、Iris。无真实IP、服务器连接记录、账户、地图缓存、玩家存档或第三方二进制；连接地址向服主索取。
- verify_lock.py：原有31项锁验证；tools/reference/build-packs.ps1 / render-guide.js / ResolvePack.java 只是历史参考，不是当前 v2.3 打包入口。

外部素材仍使用官方 Modrinth 下载清单：Subtly Glowing Ores 1.21.9（标准/沉浸），Complementary Reimagined r5.10.1（沉浸）。项目、版本、URL、SHA、大小详见唯一锁；没有许可证授权判断，也不提交二进制到仓库。如需再次分发二进制须核对上游许可证。

沉浸档 Iris 启用原 Complementary 光影。v2.3 的 shaderpacks/ComplementaryReimagined_r5.10.1.zip.txt 仅设置 GLOWING_ORE_MASTER=2、COLORED_LIGHTING=128（最低4区块），其余画质仍为作者默认；客户端视觉不改变实际服务器光照。标准及轻量无 shader；标准/沉浸默认关闭实体雷达、洞穴地图和地图传送。为完全复现发布字节，轻量、标准旧README中“沉浸版默认关闭”的历史句子未改（这两档实际不含光影）；正式后续修订时可同步文案，不影响沉浸v2.2配置及当前网页。

## 原版重建验证（2026-12-29；v2.2 历史结果）

从已审核仓库锁重建一次，31项官方外部清单校验通过；三档参考包原始SHA均匹配锁，成员数、路径、索引 JSON 和覆盖文本逐字节相同：

| 档位 | 外部文件 | ZIP成员 | 成员字节 | 整体 ZIP SHA |
|---|---:|---:|---|---|
| 轻量 v2 | 12 | 3 | 完全相同 | 不同 |
| 标准 v2 | 25 | 6 | 完全相同 | 不同 |
| 沉浸 v2.2 | 31 | 7 | 完全相同 | 不同 |

共16/16成员 byte-match，无资源/JAR捆绑。参考和重建整体SHA见 BUILD-PACKS-VALIDATION.json；ZIP压缩器、时间戳等封装不同，不意味着原正式包应替换。此次不下载、不修改网页、不启动客户端、未验证帧率/光影渲染与第三方文件当前可用性；过往依赖解析结果非本次图形联测。

## v2.3 配置修订（2026-12-31）

仅改变沉浸档版本/README和新增两个光影参数；31项依赖清单完全相同。现行三档17个内容成员与参考ZIP逐字节检查一致，未启动真人图形客户端；4区块追踪可能影响性能，玩家可关闭。旧 v2.2 保留。

## 后续升级顺序

1. 核实目标 Minecraft/Fabric/Java 与官方支持，据实更新唯一锁，检查依赖冲突；只从授权官方源选择素材，锁版本和哈希。
2. 维护共用模板与档位差异，不复制三份配置；保留安全默认，光影开启、作者默认配置不意外回落。
3. 明确新版本发行 spec、审查成员SHA；当前工具遇未审核内容漂移会拒绝。新版本更新 spec 与锁后核对生成成员，旧正式制品与SHA留回退。
4. 生成候选，核验元数据与覆盖项；新增/变更原生运行依赖才做代表性客户端启动验证。另获发布授权后更新正式制品、锁中的归档SHA和大小、网页链接及下载SHA清单。不自动发布。

仓库只保存生成器、锁、文本配置及验证证据，实际下载包由批准的发行流程输出。此次候选没有上传线上。
