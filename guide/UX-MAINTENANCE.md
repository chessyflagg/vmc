# 任务、奖励与网页同源维护（P3）

## 唯一数据源
| 内容 | 游戏真实数据 | 网页读取 |
|---|---|---|
| 个人剧情、每日目标、物品及直接经验 | Quests/storage/quests.yml（Quests实际加载） | guide/game_data.py 直接提取已允许公开的字段；禁止读取玩家日志/密码/暗号 |
| 每日附赠两种券 | WastelandProgression JAR 内 daily-coupon-policy.properties，实际发放、菜单和通知共用 | 读取当前安装的同一个JAR的策略资源；缺失旧版本资源时仅提示以游戏内为准 |
| 世界章目标、贡献、分档、共享与保底 | 当前有效已批准目录、已冻结的章规则及实际ledger | 已批准目录生成的 public-plan.json / guide/content/p3-plan.json；实时公开进度从 p3-public-world.json，禁止手工编辑导出的奖品列表 |
| 周常、远征、节日和突发事件模版 | loop-rewards.yml 等已有配置 | 直接读取现有模板；运行中活动按 expansion.properties 的冻结周期实际值，每分钟刷新 |
| 当前玩家状态、奖励资格与回执 | Quests 和P3原生本人的记录 | 网页只显示全服公共进度，不输出个人回执、UUID、未发现坐标 |
| 机械目录 | WastelandMechanicalLocale JAR 的109项词库 | 同词库派生 mechanical-index.tsv，保留原英文与ID |

## 更新流程
1. 备份必要文件，修改真实数据源（冻结目录应走批准修订，不能手工篡改哈希），先做配置/版本验证。
2. 在隔离服验证新版本；正式停启/原生重读后确认描述的实际数值已生效。
3. 沿现有部署工具执行 python3 guide/build.py --publish。此步骤统一重新生成全部公开规则、命令、任务、奖品和回退页面；失败保持旧版本并排查报错，不手工修单页。
4. 现有 guide/tick.sh 与 refresh_status.py 按分钟同步公开实时进度和周期状态。静态内容仅在配置正式生效的发布时重新生成，不添加每tick扫描、后台重建或新服务。
5. 日常券数量属于已验证的幂等发放规则；如未来调整，不仅替换策略数值，还需审查既有同日领取记录与版本/截止边界，不能重新发放已经领取的权益。
6. 对照游戏内 /menu tasks、/menu today、/menu contribution、/menu chapterrewards、/menu events 和网页对应页面，确认新值、禁用状态、未知数据降级及旧锚点，不重复测试已通过的共同机制。

## 体验入口
行动面板 /menu；文字回退 /menu text；个人 /menu tasks；日常 /menu today；活动 /menu events；科技 /menu tech；本人贡献 /menu contribution；本章预览 /menu chapterrewards；本人待领 /menu rewards、历史 /wq rewards；收藏 /menu collection。详情可固定一个个人任务、世界目标或活动；/menu track off 可取消，个人任务固定在重新登录后仍保留。