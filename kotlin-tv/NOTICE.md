# 原生版第三方声明

2026-12-27 参考 N3urda/hongguoTV 的两个 GPL-3.0-only 提案，按我方网络客户端和 Media3 版本适配。

- [#234 · 设备内 IPv4 选择](https://github.com/N3urda/hongguoTV/pull/234)，提交 `5e1c86425266bcd12d068e6638a558d58a4fc673`
- [#228 · HEVC 软件解码标记](https://github.com/N3urda/hongguoTV/pull/228)，提交 `7874feca303ee3e6e95927cf521e6a94fa3eede6`

本次还参考了 [jackotom/hongguo-drama 10.4.8](https://github.com/jackotom/hongguo-drama/releases/tag/v10.4.8) 的新剧榜入口、
[多季搜索与播放恢复](https://github.com/jackotom/hongguo-drama/commit/b6dc8d24eb2ee45b68312745a2f9caf0462855bc)、
[预加载取消](https://github.com/jackotom/hongguo-drama/commit/e5818f5148e57d544309cb6f74e308b0199bcb16)、
[旧记录保护](https://github.com/jackotom/hongguo-drama/commit/ef21cee951e520cccea474f351350095cf131e4f) 和
[分段读取](https://github.com/jackotom/hongguo-drama/commit/11902db6d8e7849a0f43019a3deea5b68af7ecb2) 的处理思路。
相关功能以 Kotlin 实现，沿用 Android 本地存储与原生播放器。

2026-11-21 播放修复参考 jackotom/hongguo-drama（GPL-3.0-only），固定提交
`92df757ed7be8ea658ee274a6a429b77f49e54e8` 的 `src/native/app-source.js` 与
`src/native/playback-v5.js`：https://github.com/jackotom/hongguo-drama/commit/92df757ed7be8ea658ee274a6a429b77f49e54e8 。
移植 video_tab 无正文 GET 请求、V5 空正文摘要和按精确分集解析的新容器；保留本项目电视档位、
匿名内存会话、取消机制、预加载及账号/记录存储。GET 优先策略同时参考 tsukiyo-zero/hongguoTV
`d804109cb34448abfbed5d404a59ff68300181b4`；没有移植其宽松分集回退。

2026-11-24 播放恢复移植自 N3urda/hongguoTV（GPL-3.0-only）
`ef328f3a3dc28479d90608a507996136672cf946`：
https://github.com/N3urda/hongguoTV/commit/ef328f3a3dc28479d90608a507996136672cf946 。
同步纯 Kotlin V5 签名字段 21、当前 App preload 请求，以及 App 模型提供的兼容编码回退。
保留本项目严格分集匹配、匿名会话、账号/观看记录、Media3 播放与更新器；不包含原生签名 SDK。

播放五头签名参考 jycao2/hongguoTV 的 13aa8e7 提交（GPL-3.0-only），算法源自
LanZhan-Harmony/PhoenixReadApi 的 SignPlayer（Copyright (c) 2026 LanZhan，MIT）。
完整 MIT 声明位于 app/src/main/assets/licenses/PhoenixReadApi-MIT.txt，并随 APK 打包。

- https://github.com/jycao2/hongguoTV/commit/13aa8e7222d6894b921db14b0bc6106762f54ff9
- https://github.com/LanZhan-Harmony/PhoenixReadApi

`core` 中内容请求签名、Spade URL / key 处理、MP4 CENC 处理是以下 GPL-3.0 源码的 Kotlin 移植：

- drpys, `spider/js/红果果[短].js`
- https://github.com/woshishiq1/drpys/tree/22261adfa31435e3b3ef5a730b8a2a75bcaf1715
- 本仓库对照源：`../server/vendor/hongguo.cjs`，取回于 2026-09-21。
- 本版改动：完整 Kotlin 实现；签名只选择已验证的 hash branch 0；加密媒体通过 Media3 DataSource 直接读取；增加样本边界检查、子样本处理和 AVC 原始编码恢复。

`kotlin-tv/` 原生应用源码和派生实现以 GPL-3.0-only 发布，许可证全文见 `LICENSE`。发布 APK 时同时提供本分支对应源码、Gradle 包装器和构建说明。APK 不包含 Node、React Native、JavaScript 引擎或该 JavaScript 源文件。`tools/signing-oracle.cjs` 仅为开发期生成对照测试数据的工具，不参与应用构建或运行。

其他依赖：

- 2026-10-27 功能移植参考 tsukiyo-zero/hongguoTV，GPL-3.0-only，快照 `a99cd6036ea3cf823f98ab69ea36d95fb871e159`：https://github.com/tsukiyo-zero/hongguoTV 。移植公开的原生账户、搜索、发现、排行榜、相关作品、评论弹幕、解码能力与配套测试；保留本项目包名、素材、签名、搜索兜底及播放队列修复。参考实现的账户接口协议来源同时见其 `docs/ACCOUNT_SYNC.md`。
- 同轮工具功能参考 jycao2/hongguoTV，GPL-3.0-only，快照 `20d3f641b8feeb76c9f7a6a90909b6a85d578ec1`：https://github.com/jycao2/hongguoTV 。借鉴按剧跳过、收藏分组、备份、遥控器偏好、诊断与可选片源等功能；不移植安装统计、应用更新或设置页面。
- 原生评论表情素材及映射随 tsukiyo-zero 公开源码移植，保留其源码声明，独立来源说明见随源码交付的素材文件。

- 本地 Android 6 搜索修复参考 jycao2/hongguoTV 的 GPL-3.0-only 接口适配，提交 `7e4dfb5d7f4e406a49d3199f2cf05f25cbb83966`（2026-10-22）：https://github.com/jycao2/hongguoTV/commit/7e4dfb5d7f4e406a49d3199f2cf05f25cbb83966 。仅移植新版站点搜索接口与类型区分；保留本地播放与 Android 6 改动。

- ZXing core（本机生成手机输入、备份与登录二维码）：https://github.com/zxing/zxing — Apache-2.0
- Kotlin 标准库：https://github.com/JetBrains/kotlin — Apache-2.0
- AndroidX Media3：https://github.com/androidx/media — Apache-2.0
- OkHttp / Okio：https://github.com/square/okhttp / https://github.com/square/okio — Apache-2.0
- Bouncy Castle SM3：https://github.com/bcgit/bc-java — MIT
- jsoup（仅解析官网 HTML，不执行网页脚本）：https://jsoup.org/ — MIT
- Android desugar_jdk_libs：https://github.com/google/desugar_jdk_libs — GPL-2.0 with Classpath Exception
- org.json（仅 JVM 工具，APK 使用 Android 内置实现）：https://github.com/stleary/JSON-java — 公有领域声明
- JUnit（仅测试）：https://github.com/junit-team/junit4 — EPL-1.0

应用图标和 TV banner 沿用本仓库素材。这里的应用不是内容平台官方客户端。

2026-11-24 SDK 会话播放恢复参考 jackotom/hongguo-drama（GPL-3.0-only）固定提交
`ea5a852f65acdc4c5b11265ca13b03d115096dc7`：
https://github.com/jackotom/hongguo-drama/commit/ea5a852f65acdc4c5b11265ca13b03d115096dc7 。
参考 `scripts/sdk-playback/resolve_cli.py` 及 `scripts/sdk-playback/vendor/phone_account/`
中的匿名设备注册、SDI 会话交换、V5 签名封装与播放请求；对应源码来源链见该目录的
`SOURCE.md`，其固定子集来源为 waligoraamodio288-rgb/hongguo-desktop-releases
v1.0.104 的对应第三方源码归档。
本项目将上述协议移植为纯 Kotlin，复用已有的 V5 摘要实现与公开协议常量，增加严格分集匹配、
请求大小和重试边界、取消处理及离线互操作向量。APK 不包含上游桌面执行文件、Python、Unicorn
或原应用的 SDK 二进制，运行时不下载 SDK；匿名注册身份、Cookie 和会话令牌与用户账号隔离并仅存内存。

2026-11-28 完整分集目录修复参考 N3urda/hongguoTV（GPL-3.0-only）固定提交
`615b0c5b5e3fc5202512da6c279ba4498736bbea`：
https://github.com/N3urda/hongguoTV/commit/615b0c5b5e3fc5202512da6c279ba4498736bbea 。
移植 EpisodeDirectory 与目录 API 回退，保留数字集号和原顺序；适配本项目的取消机制与有界超时。

2026-12-11 播放协议、搜索与播放器恢复修复参考 N3urda/hongguoTV（GPL-3.0-only），
固定版本 kotlin-v0.16.36、提交 `1727044b3101bd59e489c33fd7f963f2547e95e1`：
https://github.com/N3urda/hongguoTV/commit/1727044b3101bd59e489c33fd7f963f2547e95e1 。
适配其中 0.16.30 单集播放协议、0.16.31 缓冲恢复、0.16.34 目录错误分类、0.16.35 匿名搜索与分页、
0.16.36 实际尺寸与兼容片源恢复；保留我方原生播放列表、账号隔离和更新方式。
