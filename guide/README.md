# 废土复兴玩家手册
本目录是指南的唯一维护入口。公开页面与蓝图地图分离，保留原 URL 和兼容锚点。

## 目录
- content/start.html、play.html、admin.html：对应玩家/管理员文案。
- content/p3-commands.json：当前正式赛季命令源（分类、命令、标题、描述、搜索词、常用顺序）；content/commands.json 仅为旧版回退。
- content/tech.tsv：科技名称索引，更新插件或汉化后按实际启用物品重新导出；tech-intro.html 为玩法/发展路线，tech-sources.html 保留项目出处。
- content/changelog.json：玩家可见变更；日期为北京时间，最新在前。
- assets/style.css、app.js：共用样式、检索、复制、状态轮询。
- build.py：用 Python 标准库校验数据、链接、锚点并逐文件原子生成 public/；--publish 同步至 BlueMap 现有 webroot 作为兼容回退。
- httpd.conf、serve.sh：系统现有 BusyBox httpd，仅监听 127.0.0.1:18764，静态根为 public/。不安装新软件、不启用 CGI、不对外新增端口，日志不另行累积。
- refresh_status.py：调用已有 ../status.py，只保留公开字段（状态、版本、在线/上限、采样时间），每分钟原子更新 JSON。维护锁持有期间为维护中，手动 hold 状态单独处理。探测失败不显示 0 人；页面超过 150 秒显示状态未更新，隐藏页面暂停轮询。
- tick.sh：由 ops 现有 cron 每分钟执行；保证独立网页服务运行，并更新状态。重启主机时 cron 随系统启动，最迟约一分钟；不依赖用户登录。没有新增 systemd 服务或后台监控程序。
- .runtime/：进程 PID、锁、手动停止标记（无需备份）；public/ 是生成物，可重新生成。

## 常用命令（游戏目录下）
    cd /path/to/server-instance/guide
    python3 build.py               # 仅生成独立网页
    python3 build.py --publish     # 校验、生成并同步原 BlueMap 路径
    python3 refresh_status.py --check
    python3 refresh_status.py --self-test
    ./tick.sh
    ./serve.sh status
    ./serve.sh stop                # 保留 hold，cron 不误重启
    ./serve.sh start
    curl -fsS http://127.0.0.1:18764/guide/status.json

## 发布、故障排查与安全
公开入口保持 https://guide.example.invalid/guide-zh.html、/tech-zh.html、/guide/*（地图 / 保持 18763）。
Cloudflare Tunnel 为远程管理：将同一 hostname 的路径正则 ^/(guide-zh\.html|tech-zh\.html|guide/.*)$ 配到 HTTP 127.0.0.1:18764，放在当前全路径 BlueMap 规则之前；原 18763 地图规则保留。不需重启 cloudflared。核验指南、科技、状态文件、地图均 HTTP 200，并确认状态路径不被缓存。若 Tunnel 尚未调整，BlueMap 副本可正常在线访问，但 Minecraft 停服时网页也会中断。HTTPD 即使正常也不能代表外网 FRP 游戏入口可达。
本机服务独立于 Minecraft；整台主机或 Tunnel 中断无法提供网页。若公网故障先检查本机 18764，再看 Tunnel 规则及 Cloudflare 缓存。仅服务 public/；不要把源目录、服务器配置、密钥、日志、玩家身份暴露出去。
恢复：在现有两份校验备份中恢复 guide/content、assets、脚本和文档，执行 build.py --publish，启动服务与 tick。若移除指南独立服务，先把 Cloudflare 路由改回原 BlueMap 18763，再 ./serve.sh stop，移除 cron 的 GUIDE 区块和 guide/（保留必要内容源的备份）；原 BlueMap 页面不必立刻删除。现有游戏启停和地图不受影响。
更新：系统 BusyBox 由常规 APT 维护；指南无第三方前端依赖。修改代码或配置前先生成隔离副本，验证后发布。

## 每次服务器变动的维护提示词（可复制）
每次修改正式游戏服务器前，检查本次变动是否影响：
1. 连接、版本、客户端模组、语音及地图；
2. 生存规则、刷怪/感染、死亡惩罚、事件、任务、时代条件及奖励；
3. 科技物品、中文显示、插件功能、领地、权限、玩家和管理员命令；
4. 近期可感知的玩家变化。
只改相应 content 文件，不直接改 public/ 或 bluemap/web 里的生成页面。指令必须按真实权限和实测行为更新，科技索引来自当前实际启用物品及语言配置。玩法说明简短、自然，不复制同一信息到多个页面，不加入无用宣传语或内部技术说明。只有正式上线并验证的变动写入 changelog.json；计划维护只由状态标识体现，日常重启、内部缓存、无感知维护不充当玩家更新。维护时保留旧 URL 和链接，管理员文档不含真实密钥、内部账号或业务隐私。生成后检查移动端与桌面端、导航、搜索、复制、命令权限、链接、状态失效显示和原地图入口，再发布。正式服若需要重启，先通知玩家并按服主指定时机执行。


## 当前路由验收
独立 HTTP 本机已启动并通过健康检查；原公网路径经 BlueMap 兼容副本全部 HTTP 200。Cloudflare 浏览器未登录，远程控制台路径路由尚未切换；在管理员登录后按上述规则添加并验证。

## 玩法百科与世界进度（2026-12-25）
- /guide/mechanics.html、quests.html、world.html、events.html：生存机制、个人任务图鉴、共享世界战役与事件日历，入口在玩法总览。
- game_data.py 只读读取 Quests/storage/quests.yml、WastelandProgression/campaign.tsv/difficulty-profiles.yml/calendar.yml/rotation.yml/event-rules.yml/expeditions.yml、xApocalypse/infection.yml、AirdropPro/config.yml，以及已部署的相关 Java 源码常量和各维度已保存 game_rules.dat。YAML 使用系统已有 PyYAML；未新增包。生成内容源 content/game-data.json（不直接编辑），game_pages.py 负责渲染。build.py 默认重新提取源数据并核对世界账本指纹；源配置改变后执行 python3 guide/build.py --publish（在游戏根目录），不需要重启 MC；若实际战役定义不匹配则拒绝生成。
- refresh_status.py 在原一分钟 cron 中增加 world.json，读取 Java Properties 原子持久化账本，严格核对 schema、战役指纹、目标数量及前置。只发布篇章进度、日期、开放活动、公开目标与奖励，不读取 Quests/data/、不公开玩家姓名/UUID/贡献明细、尚未生成的随机事件、谜题答案、私密坐标或原始账本。历史个人荣誉和贡献者在游戏内 /wq history 与 /wq contributions 查看。页面隐藏时停止刷新，超过150秒或数据无效显示暂不可用，不伪造0。
- 静态页面 CSS/JS 使用内容哈希查询参数，更新后不受旧浏览器/Cloudflare静态资源缓存影响。原 Tunnel /guide/.* 路径规则也涵盖新增页面和 world.json；当前独立路径切换留待管理员后续处理，BlueMap 兼容副本仍同步，不更改地图入口。
- 维护提示词补充：变更任务、章节、事件模板、刷怪难度、感染药品、空投、奖励与死亡规则时，先校验正式配置和实际插件行为。源数据可自动重建；若变更 Java 中的算法（时代切换、喘息、活动调度、奖励规则），同步复核 game_pages.py 的玩家可读说明和 game_data.py 的字段白名单。死亡保留规则检查各维度 gamerule minecraft:keep_inventory；生成读取持久化值，应在游戏保存后更新。谜题答案、玩家身份、内部事务和原始账本禁止作为网页内容。刷新并验证 world.json 时间及页面，保留原导航与旧链接。

2026-12-25 分流验收：独立指南路由已生效，公网探针验证 18764 返回200、18763返回404，地图根目录仍走18763。

## 公告、维护和反馈（2026-12-25）
- 公告单一源：guide/content/announcement.json。首次登录当前公告版本显示一次，玩家存档持久化只记最后公告 ID；不另存玩家阅读日志。网页首页只在公告有效期内展示。
- 发布/更换公告：在游戏根目录执行 `python3 guide/notice.py announce "标题" "简短说明" --days 7`，同一条公告重新编辑请保持原 id；取消 `python3 guide/notice.py clear-announcement`；查看 `python3 guide/notice.py check`。详细历史仍写 changelog.json 后 build.py --publish。
- 维护：`./restart.sh 60 "本次维护原因"`，保留原60/15秒游戏广播、保存/锁/失败保护；同步网页倒计时与恢复，维护恢复后的登录提醒30分钟内每人一次。Ctrl+C取消倒计时会清除网页公告。其他经过批准的部署脚本可在同一维护锁内依次调用 notice.py begin N "说明"、stopping、finish，失败时 cancel；没有专属记录的旧流程仍显示通用维护状态。公告状态过期自动失效；无新增常驻服务。
- 反馈入口：`/feedback 内容`，匿名公开，默认待处理；不公开玩家名、UUID。管理员仅用服务器控制台 `feedbackadmin list [all]`、`feedbackadmin show 编号`、`feedbackadmin status 编号 pending|working|resolved|declined`、`feedbackadmin hide 编号`；公示同步故障 `feedbackadmin sync`。原文与游戏身份仅在 plugins/WastelandProgression/feedback-private.json（0600）。离线认证服不允许游戏内OP读原文；管理员 show 会输出到现有控制台日志，敏感查看优先直接读私有文件。
- 反馈限频1分钟、每24小时5条、180字，不接受链接、邮箱、长号码或疑似密钥；最多300条，已处理60日到期在下一次写入或启动时清理，未处理不自动删除，满则拒绝；网页公示最近100条。公示文件 guide/public/guide/feedback.json 和 BlueMap 回退副本为单文件原子替换，不累积日志。
- 维护提示词：每次面向玩家的重要变更在正式验收后同步公告 id/标题/摘要/失效时间及 changelog.json；涉及反馈状态只修改原生管理命令，不手改公开派生 JSON；勿将私有反馈文件放进网页根目录。网页 build 发布后检查首页、反馈页、命令页、更新日志、两份状态镜像及过期/取消/恢复场景。

## 区域复兴
- region_public_reader.py 读取区域账本与原子运行状态；无新增服务，既有60秒刷新。未发现区域隐藏坐标和目标；恢复但未核实时不显示功能已启用。随区域配置、任务及运行状态协议升级同步验证。


## 规则透明度和改版检查（2026-12-26）

| 游戏改动 | 网页应同步的内容 | 来源/校验 |
| --- | --- | --- |
| 世界章节目标、前置、数量 | 世界进度、当前状态、章节目标 | campaign.tsv 与存档指纹；构建拒绝不匹配 |
| P2章节奖励、目标权重、三选一 | 每章展开后的奖励分权重、整章共享物资池、10/35分档及各选项 | 部署的 WastelandProgression JAR 三个 p2a-*.tsv；逐章100分、目标ID/数量/类型、6个选项与材料译名校验 |
| 原贡献与时代推进、称号、旧补给 | 两套积分用途、实际门槛、补给与荣誉、/wq claim、/wq contributions | CampaignLedger.java、P2AAllocation.java、ChoiceTier.java；算法变更必须核对 game_pages.py |
| 随机/周常/节日/远征、据点防守 | 当前活动、未来模板、领奖条件、保底、物资池、活动怪隔离 | rotation/calendar/expeditions/event-rules.yml、ExpansionLedger/EventRewardPool/DefensePlan.java；关键防守常数改变时构建失败提示复核 |
| 刷怪、血月、感染、药品、死亡 | 生存机制和事件页 | difficulty-profiles、ChapterPressure、SpawnBalance、xApocalypse、AirdropPro、持久化 gamerule |
| 领地、营地、TPA及许可 | 生存机制、个人营地、命令速查 | TPHandler、LandClaimPlugin 当前配置；TPGuard/Gateway 规则变化需复核文案 |
| 任务、新命令、功能入口、客户端模组 | 任务图鉴、玩法总览、命令索引、新手入门以及下载清单 | Quests配置、commands.json、pack SHA256；核对非OP真实行为 |
| 区域阶段与公开奖励 | world.json 和区域复兴部分 | 只发布已发现、已校验的公开节点，不泄露隐藏坐标、谜题答案、玩家身份 |

发布前：更新正式插件及与其一致的 development-source，确认数据读取源与规则吻合；先执行隔离 build.generate() 验证，无需重启游戏。再执行 python3 guide/build.py --publish，验证公网 /guide/world.html、/guide/events.html、/guide/mechanics.html、/guide/quests.html、/guide/commands.html、/guide/changelog.html、/guide/status.json、/guide/world.json，以及手机端章节折叠、页面内跳转、规则表。实际游戏变化时同步更新 changelog 和必要公告；纯网页更新只写一条简洁日志。不手工编辑派生 game-data.json 或公开 HTML。切勿将私有账本、身份、密钥、原始日志纳入网页。旧奖励回执与历史荣誉不可因网页改动重算。

## P3 同源玩法与命令维护
- content/p3-plan.json 由实际16章冻结规则和已批准奖励目录导出，含共享池/个人保底/分档/盲盒权重及保底。发布须与游戏插件 p3-season/public-plan.json 逐字一致，目录 SHA 与当前赛季 pin 一致。不能手工改公开奖量。
- content/p3-commands.json 同时供网页和游戏内 /cmd 使用；常用顺序 commonOrder 一致，分类支持翻页。语言插件 JAR 内 commands.json 从此源构建，正式服务器优先读取此文件。原生权限及手册白名单决定实际可执行能力；更新清单不等于开放权限。
- 新状态 p3-public-world.json 由游戏每分钟投影；缺失/过期/目录不匹配显示不可用，不回退旧赛季。
- 改动任务、奖励、难度、区域、交通、权限、客户端或插件版本时，同步实际规则导出、玩家指令索引、公告/变更日志，保持地图和既有服务路由不变。

### P3 二轮奖励与坐骑（同源）
- reward-draft-review.json 的theme统一生成游戏内分档名称与公开plan；实际奖励目录与迁移pin必须一致。发布包p3-plan包含 mountRewards、chapterHonors、rewardNames、outcome；游戏资源mount-rewards-v1.json/chapter-honors-v1.json定义额外荣誉，旧版本已发回执与模板不能改写。
- 坐骑入口 /menu travel → 马厩、管理、召回；/ns storage、/ns manage、/ns call。章纪念物领取后发附加坐骑或章荣誉；/wq titles、/pets。指令索引107项，前9常用层不增挤占。实际NativeNobleSteeds存取与死亡保留原生；新模板需检查相应类型和属性，不能以新rewardKey重发旧奖。
- 交通权益入口 /menu travel 同时显示本人券余额、已亲访公共站点中文名称与就绪/待加载/锁定原因及坐标券用法；未亲访/隐藏站点不显示。航线可用 /wq travel route <站点ID> confirm 直接确认，仅按需异步加载已生成核实/落点区块，不生成新区块、不持久强制加载；/cmd common 与 /cmd full 索引保持原权限与前9常用层不变。
- 发布后更新公告/日志一次，按实际生效目录，不把QA内容当玩家通知。


## 任务和奖励同步维护
参见 UX-MAINTENANCE.md。新版本正式生效后，执行 python3 guide/build.py --publish 统一生成；实时进度由现有刷新任务同步，不手工重复维护奖品数量。

## 2026-12-28 视觉及索引性能
- 共用 CSS/模板负责导航、任务进度、奖励分层与移动端显示；不复制游戏数据。科技索引仍由 tech.tsv 与 addon 索引的同一行集合生成：快速页首批 40 项，首次搜索/翻页按需获取内容版本化 JSON；完整静态页保留无 JavaScript 和浏览器查找回退。
- 发布时保持 CSS/JS 内容哈希查询参数，静态资产既有浏览器缓存；动态 status/world/feedback JSON 保持及时更新。避免把实时状态与静态资产统一设长缓存。
- 一次桌面及移动核心路径验收，抽查规则版本边界和科技搜索，不新增依赖或后台服务。首页首屏必要压缩资产以 50KB 为预算，避免外部字体、大图、自动加载地图与重动画。

## 源码仓库：离线演示与外部实例（不部署）

在干净源码仓根目录执行：

    python3 guide/test_demo.py
    python3 guide/build.py --demo
    python3 -m http.server 8765 --bind 127.0.0.1 --directory build-output/guide-demo/public

浏览 http://127.0.0.1:8765/guide-zh.html。标准库即可生成；演示读取仓内已审核的公开规则投影 content/game-data.json、P3 公布计划与同源的 P4 规则文件，验证旧战役指纹/校验以及四项同源规则。它重新投影一个**全部章节锁定的假设性预览**，不读取实际世界进度、排行榜、公告实时状态、真实反馈或玩家信息。页面统一标注离线演示，地图、皮肤图像和整合包下载不可用；科技查询使用生成的本地静态索引。无需下载模组或安装 PyYAML；重复生成不覆盖归档公开规则快照，也不写入正常 guide/public。

需要使用一处有授权的真实实例重新提取规则时，在源码仓库（而非运行中的目录）执行：

    python3 guide/build.py --instance-root /path/to/authorized-instance --output build-output/guide-instance/public

该显式模式仅读取实例，不允许 --publish，生成目录必须在实例之外。需要 PyYAML、实例 plugins/WastelandProgression 的实际规则、战役指纹凭据及开发源码、唯一部署 JAR，Quests/TPHandler/LandClaim/xApocalypse/AirdropPro 的配置和已保存游戏规则，并从实例 guide/packs、guide/skins 读取明确授权且哈希匹配的资产。生成器保留原有 fail-closed 检查；缺少真实输入或与当前策略不一致应报错，不会自动回退到演示。不要提交实例配置、账本和状态文件。若需刷新源码中的公开规则快照，应另审生成的公开字段后更新，而非把运行目录拷贝进仓库。

现有生产目录无参数运行与 --publish 原方式不变；后者仍仅用于该实例自有的指南目录。演示输出禁止使用发布参数。
