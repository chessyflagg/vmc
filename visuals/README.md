# 收藏品材质
七件原创 32×32 纹理使用可选客户端资源包，无需额外插件。以持有的 Minecraft Java 26.4.1 客户端 JAR 作为原版模型定义输入，不把客户端 JAR 或原版模型文件提交到源码仓库。

Python 3.11+，安装 Pillow 后执行：
```
python visuals/build.py --client-jar /path/to/26.4.1.jar --out /path/to/empty-output
```
可在有 NotoSansCJK 字体的 Linux 上附加 `--preview` 生成预览。输出 ZIP 资源包及 SHA256/SHA1 清单。普通钟、罗盘、铁粒、紫水晶碎片、灯笼完整保留原版模型；收藏品模型固定用于背包与展示框，普通钟/罗盘用于正常导航。放置世界里的灯笼不会变成特殊方块。接受、拒绝、移除资源包不影响奖励资格或功能。

发布时先确认资源包与 `guide/content/collectibles.json` 的哈希、五种真实章节ID及两个节日签到ID相符；将 ZIP 和放大预览按清单放到实例 `guide/collectibles/`，网页构建自动校验；不在生产服主动强制下发。无资源包仍正常游玩。旧款物品不因外观重复发放。更换高版本前重新从目标版本客户端读取原版模型并核对模型格式。
