# 影视仓（手机端）

<p align="center">
  <strong>面向 Android 手机的 TVBox 风格影视客户端</strong><br>
  <sub>Android media client · Community-maintained enhanced fork</sub>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-Android-green" alt="Android">
  <img src="https://img.shields.io/badge/Language-Java-orange" alt="Java">
  <img src="https://img.shields.io/badge/Version-3.2-blue" alt="Version 3.2">
  <img src="https://img.shields.io/badge/License-AGPL--3.0-blue" alt="AGPL-3.0">
</p>

## 项目简介

影视仓是一款以手机触屏操作为主要目标的 Android 客户端。项目保留 TVBox 风格的数据源配置、点播、直播、短剧和视频播放能力，并在此基础上扩展音乐播放、下载管理、投屏会话、画中画、内容发现、片头片尾跳过及诊断日志等模块。

本仓库是在 [Gladglod/MBox](https://github.com/Gladglod/MBox) 基础上的二次开发；该上游项目说明其基于 [TVBoxOS](https://github.com/q215613905/TVBoxOS) 改造。本项目不是上述项目的官方发行版本，也不代表任何第三方内容平台。

影视仓本身是客户端，不是影视、直播或音乐内容服务器。在线内容取决于用户配置的数据源、第三方接口和网络环境。

## 界面预览

| 首页 | 我的 | 视频播放 |
|:---:|:---:|:---:|
| <img src="UI/首页.jpg" alt="首页" width="260"> | <img src="UI/我的页面.jpg" alt="我的页面" width="260"> | <img src="UI/播放页面.jpg" alt="播放页面" width="260"> |

## 功能说明

### 1. 影视点播

- **数据源管理：** 支持导入、添加和切换 TVBox 风格点播配置；可使用站点、解析线路及爬虫配置获取内容。
- **浏览与搜索：** 支持首页推荐、分类浏览、站内搜索、快速搜索、影片详情、选集和播放线路选择。
- **首页推荐：** 提供豆瓣热播、当前站点推荐和本地观看历史等来源选项；推荐内容能否打开，仍取决于当前站点是否存在对应资源。
- **内容发现：** 内置 TMDB 电影 / 电视剧发现页，可按趋势、类型和关键词浏览或查看详情。使用前需要自行配置有效的 TMDB API Key；该页面提供的是内容资料，不代表一定能在当前数据源中播放。
- **爬虫运行：** 保留 Java Spider / JAR 加载和 QuickJS JavaScript 运行组件。爬虫脚本由数据源提供，脚本兼容性和安全性取决于来源。

### 2. 直播

- 支持导入直播配置、频道分组、频道切换和直播播放。
- 提供 EPG 节目单相关页面与显示设置；节目单是否完整取决于配置的 EPG 地址和服务端数据。
- 直播播放内核、画面比例及相关显示选项可在设置中调整。

### 3. 短剧

- 提供独立的短剧浏览入口和短剧源管理页面。
- 可从已配置的站点分类中识别短剧相关分类，也支持用户管理短剧源及其显示状态。
- 短剧内容仍由用户配置的点播源提供，并非应用内置内容库。

### 4. 视频播放器

- **播放内核：** 播放器模块使用 AndroidX Media3（ExoPlayer）及 Jellyfin FFmpeg 解码扩展，同时保留 IJK / DKPlayer 相关播放组件和 Native 库。
- **流媒体协议：** 工程集成 HLS、DASH、RTSP、RTMP 等 Media3 扩展；实际能否播放取决于地址、编码格式、设备性能和服务端支持。
- **播放控制：** 支持倍速、画面比例、播放进度控制，以及播放器提供的音轨、视频轨和字幕相关操作。
- **弹幕：** 集成弹幕显示组件，并提供弹幕接口、显示样式和播放参数设置。
- **手势操作：** 播放页提供触摸手势控制；可用手势及具体行为以应用内播放设置为准。
- **本地播放：** 提供本地文件浏览 / 播放入口。
- **片头片尾跳过：** 可配置 IntroDB / TheIntroDB 等片头片尾数据源；匹配到影片和集数信息后，可自动跳过片头或按设置处理片尾。数据匹配失败、接口不可用或影片信息不准确时，该功能可能无法生效。

### 5. 视频下载

- 可从影片详情页选择剧集并创建下载任务。
- 下载管理支持任务排队、并发控制、暂停、继续、删除和进度展示。
- 下载器针对直链和 M3U8 分段流分别处理；网络异常、源站限制、加密方式或链接过期均可能导致任务失败。
- 下载文件保存在应用管理的目录中。下载功能不代表用户因此获得相关作品的复制、保存或传播权利。

### 6. 投屏与小窗播放

- **DLNA 投屏：** 可发现兼容的 DLNA 播放设备并发起媒体投送；增加了投屏资源解析、本地媒体代理、队列条目和前台会话服务等实现。
- **会话控制：** 投屏期间可通过常驻会话服务维持控制和状态更新；实际设备兼容性取决于接收端协议实现和局域网环境。
- **系统画中画：** 支持 Android 画中画模式。
- **悬浮小窗：** 另提供应用悬浮层小窗路径，可调整窗口大小 / 位置；需要用户授予“显示在其他应用上层”等相应权限。

### 7. 音乐模块

新版增加独立的音乐入口，包含以下能力：

- **多平台搜索与歌单：** 代码内提供网易云音乐、QQ 音乐、酷狗、酷我和咪咕等平台的搜索、榜单或歌单接口适配；具体平台可用性会随第三方接口变化。
- **音源脚本：** 支持导入本地或远程 JavaScript 音源脚本，由脚本解析歌曲播放地址。请只导入可信来源的脚本。
- **个人音乐库：** 支持收藏、喜欢、最近播放、自建歌单、歌单管理和听歌记录统计。
- **歌词：** 支持 LRC 行级歌词及部分来源提供的 YRC 逐字歌词，并提供歌词显示、校准等设置。
- **后台播放：** 提供音乐播放服务、通知栏 / 锁屏控制和桌面歌词；桌面歌词需要悬浮窗权限。
- **音效处理：** 提供均衡器、低 / 高频处理、增益、立体声、混响、虚拟低音、声道处理、限幅和响度等软件音效组件，并带有预设及系统音效兼容探测。不同设备的实际听感和可用效果会有差异。
- **缓存与下载：** 提供歌曲缓存管理及音乐下载入口；可在音乐设置中查看或清理缓存。
- **歌单分享：** 支持歌单二维码 / 海报导出和从图片导入；还提供通过发送端屏幕动态编码、接收端摄像头识别的近距离数据传递方式。该功能传递的是歌单等数据，不是音频无线传输。
- **音乐备份：** 可单独导出和恢复音乐源、听歌记录、歌单、收藏、喜欢、最近播放及音乐相关设置。

### 8. 扫码与网盘凭据

- 提供二维码扫描入口，可识别 TVBox 推送端口地址并在应用内打开对应页面。
- 提供阿里云盘、夸克网盘、UC 网盘和百度网盘凭据管理；可手动导入，也可在对应登录页面尝试获取 Token / Cookie。
- 网盘凭据保存在应用私有 `SharedPreferences` 中。当前实现没有额外的 Android Keystore 加密封装；不要公开分享凭据、截图或包含凭据的设备备份。

### 9. 备份与诊断

- **影视配置备份：** JSON 备份包含数据源、直播 / EPG / DoH、主题、播放、字幕、弹幕、手势、短剧等配置，并包含观看历史和收藏。恢复时会按备份内容覆盖相应配置；媒体记录采用代码中的更新规则处理。
- **备份不包含：** 网盘 Token / Cookie、下载中的任务状态和本机下载文件路径，以及其他未列入备份范围的运行时状态。备份文件不等同于完整设备镜像。
- **崩溃诊断：** 自动记录启动过程、初始化错误和未捕获 Java 异常，写入应用私有目录 `files/crash-reports/`。
- **运行日志：** 用户可在应用设置中启用公共运行日志；启用成功后写入公共目录 `Download/MBox/`。该功能默认关闭，且需要相应的存储访问条件。日志可能包含设备信息、访问地址和运行细节，分享前请自行检查。

## 开发环境要求

以下信息直接来自当前 `build.gradle`、`gradle-wrapper.properties` 和 `gradle-daemon-jvm.properties`：

| 项目 | 当前要求 |
|---|---|
| JDK / Gradle Daemon | **JDK 21** |
| Android Gradle Plugin | **9.5.0** |
| Gradle Wrapper | **9.6.0** |
| Android Compile SDK | **API 36** |
| Android Build Tools | **36.0.0** |
| Android NDK | **29.0.14206865** |
| Java source / target | **Java 21** |
| minSdk | **28（Android 9）** |
| targetSdk | **36** |
| applicationId | `com.github.mbox.osc.dong` |
| namespace | `com.github.tvbox.osc` |
| versionName / versionCode | `3.2` / `302` |
| ABI | `arm64-v8a`、`armeabi-v7a`，分别打包 |

### 开发前准备

1. 安装支持 Android Gradle Plugin 9.5.0 的 Android Studio 或兼容 Android Gradle 构建环境。
2. 安装并选择 **JDK 21** 作为 Gradle JDK；命令行构建时可通过 `JAVA_HOME` 指向 JDK 21。
3. 在 Android SDK Manager 中安装 Android 36 Platform、Build Tools 36.0.0 和 NDK 29.0.14206865。
4. 首次同步 / 构建时需能够访问 Google Maven、Maven Central、JitPack 及工程配置的镜像仓库，以下载依赖。

### 构建命令

在项目根目录（包含 `settings.gradle` 和 `gradlew` 的 `MBox/` 目录）执行：

**Windows：**

```bat
gradlew.bat :app:assembleDebug
```

**macOS / Linux：**

```bash
chmod +x gradlew
./gradlew :app:assembleDebug
```

构建 Release：

```bash
./gradlew :app:assembleRelease
```

当前未定义 `java` 等 product flavor。ABI split 已启用且 `universalApk = false`，因此每种构建类型会分别产生以下架构 APK：

```text
app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
app/build/outputs/apk/debug/app-armeabi-v7a-debug.apk

app/build/outputs/apk/release/app-arm64-v8a-release.apk
app/build/outputs/apk/release/app-armeabi-v7a-release.apk
```

实际文件名和输出目录以本机 Gradle 构建结果为准。当前 README 更新过程中未执行完整 APK 构建验证。

### 主要工程模块

```text
MBox/
├── app/       # 应用页面、数据源、点播 / 直播、音乐、下载、投屏、设置及资源
├── player/    # Media3 / IJK / DKPlayer 播放器封装与 Native 库
├── quickjs/   # QuickJS JavaScript 运行与 Android 桥接模块
├── gradle/    # Gradle Wrapper 配置
├── build.gradle
├── settings.gradle
└── README.md
```

## 已知限制与安全注意事项

1. **系统版本：** 最低为 Android 9（API 28）；Android 8.1 及更早版本不在当前构建支持范围。
2. **CPU 架构：** 仅输出 ARM64 和 ARMv7 APK；不提供 x86 / x86_64，也不生成通用架构 APK。安装时应选择与设备 ABI 匹配的文件。
3. **第三方服务：** 数据源、解析接口、TMDB、IntroDB / TheIntroDB、音乐平台和网盘登录页面都由第三方维护，接口、授权策略、地区限制和服务可用性可能变化。
4. **媒体兼容性：** 解码能力取决于设备硬件、系统解码器、FFmpeg 扩展和媒体编码格式；不能保证所有视频、音频或直播地址都可播放。
5. **账号凭据：** 网盘 Token / Cookie 当前存于应用私有 SharedPreferences，未增加 Keystore 加密层。请勿将凭据提交到仓库或发送到公开渠道。
6. **日志隐私：** 私有崩溃报告位于应用私有目录；公共运行日志需要用户主动启用并写入 `Download/MBox/`。日志可能包含设备型号、网络地址、接口 URL 或其他运行信息，发布前请先脱敏。
7. **权限：** 相机、通知、后台服务、网络 / Wi-Fi、存储和悬浮窗权限分别用于扫码、后台播放 / 下载 / 投屏、访问网络或显示小窗。拒绝授权会使对应功能不可用。
8. **Release 签名：** 当前 `release` 构建仍使用 `signingConfigs.debug`。正式发布前必须换成开发者自行管理的 Release keystore；不要把调试签名当作正式产品签名。
9. **代码混淆：** 当前 Release 配置关闭代码压缩 / 混淆和资源收缩，以减少动态加载的 JAR、JavaScript 和 JNI 相关运行风险。发布优化应在充分测试后单独调整。
10. **构建验证：** README 中的配置是对源码的静态核对结果，不代表已在所有 IDE、SDK 镜像或设备上完成编译和兼容性测试。


## 赞赏
<img src="赞赏.png" alt="欢迎赞赏" width="480">


## 免责声明

1. **用途与责任：** 本项目仅提供媒体客户端及相关技术功能，不提供、托管或授权任何影视、电视直播、音乐作品、字幕、弹幕或第三方数据源。用户应自行确认数据源、播放地址、下载内容和分享行为具有合法授权，并遵守所在地法律法规及相关平台服务条款。
2. **版权与传播：** 用户不得利用本软件访问、下载、复制、录制、传播或商业利用其无权使用的作品或服务。因用户自行配置的数据源、脚本、接口、账号或操作引发的版权、合同、隐私或其他争议，由用户自行承担相应责任。
3. **第三方服务：** 本项目与 TMDB、音乐平台、网盘服务商、数据源站点及其他第三方服务不存在当然的隶属、代理或背书关系。第三方服务的准确性、持续可用性、内容合法性和安全性由相应服务提供方负责；本项目不作保证。
4. **账号与数据安全：** 用户应妥善保管账号、Token、Cookie、备份文件及日志。不得将个人凭据或敏感日志公开发布。使用扫码、网页登录、局域网投屏和第三方脚本前，应确认目标设备、站点及脚本来源可信。
5. **风险自担：** 软件按现状提供，不对持续可用性、无错误运行、播放成功率、第三方接口兼容性或特定用途作明示或默示保证。因使用、无法使用或依赖第三方服务造成的直接或间接损失，应依适用法律和具体责任认定处理。
6. **开源与第三方许可：** 项目许可证不替代用户对第三方数据源、服务、媒体内容和依赖组件的授权义务。使用、修改和再分发源码或二进制文件时，还应遵守本项目及每个第三方组件各自适用的许可证。

## 开源协议与致谢

本仓库包含的 `LICENSE` 文件为 **GNU Affero General Public License v3.0（AGPL-3.0）**。重新分发源码或修改版本时，请保留适用的版权声明和许可证文本，并履行 AGPL-3.0 规定的义务；通过网络向用户提供修改版程序交互服务时，应特别阅读第 13 条。`app/libs/` 和播放器 `jniLibs/` 中的第三方 JAR / AAR / Native 二进制文件，仍须分别遵守其原有许可条款。

- 许可证文件：[LICENSE](./LICENSE)
- AGPL-3.0 正文：https://www.gnu.org/licenses/agpl-3.0.html
- 直接上游：[Gladglod/MBox](https://github.com/Gladglod/MBox)
- 上游基础项目：[TVBoxOS](https://github.com/q215613905/TVBoxOS)

--
