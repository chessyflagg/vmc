# 可复现构建
- Java 25，UTF-8，源码 GuideLocale.java，plugin.yml 放在 JAR 根。
- Classpath：Paper 26.4.1 build81 API、已安装 Slimefun Legacy 4.1.86 和 JEG 2.1.78、Adventure API/key/plain text serializer 5.2.0、Gson 2.15.0，以及编译器所需的原有依赖。只使用正式版本的本地/官方依赖，不因更新重新下载不明来源 JAR。
- Windows 本次使用用户已有 <JDK25>/bin/javac 和 jar.exe；deps 取自已存在的 wasteland-progression-dev/deps 及正式服 libraries，JEG JAR 为正式服同 SHA256。
- 通用命令：javac -encoding UTF-8 -cp "<deps>/*" -d classes GuideLocale.java；复制 plugin.yml 到 classes，jar --create --file WastelandGuideLocale-1.0.0.jar -C classes .。重新打包时 ZIP 时间戳可能变化，必须重新验收并记录新 SHA256。
- 测试专用 GuideQA.jar、ViaVersion / ViaBackwards 和协议机器人仅在本次 loopback QA 使用，不可部署正式服。

