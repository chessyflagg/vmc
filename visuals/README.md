# VOLCANO 收藏品材质

九款原创 32×32 像素纹理通过可选客户端资源包实现，毋须额外插件或强制下载。构建需要持有的 Minecraft Java 26.4.1 客户端 JAR；不要将该 JAR 或原版素材提交到源码仓库。

Python 3.11+，安装 Pillow 后执行：
```shell
python visuals/build.py --client-jar /path/to/26.4.1.jar --out /path/to/empty-output
```

Linux 有 NotoSansCJK 字体时可附加 `--preview` 生成放大预览。输出 ZIP 资源包与 SHA256/SHA1 清单。前七款收藏模型完全保留；普通钟、罗盘、铁粒、紫水晶碎片、灯笼保留原版模型。新运输线调查罗盘保留原版动态指向和磁石判断，其他固定图案款更适合展示。放置世界里的灯笼不会变成特殊方块。安装、拒绝、移除材质包均不改变奖励身份、资格、属性或传送权限。

发布时核对资源包、`guide/content/collectibles.json`哈希及游戏权威模型 key。将 ZIP 与预览按清单放入实例 `guide/collectibles/`，网页构建自动校验。仅新发的达标奖励绑定样式，普通同材质不自动转换；不会因更换外观重复发奖。更换高版本前从目标版本客户端读取原版模型并核对模型格式。运输线调查罗盘的32个原创方向帧沿用原版 dispatch 的方向和条件，不读取或复制原版纹理。
