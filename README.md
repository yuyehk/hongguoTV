# 红果 TV · Android 14 定制版

适用于小米电视 S85、Android 手机和平板。源码位于 [`kotlin-tv/`](kotlin-tv/)，版本号见 [应用构建配置](kotlin-tv/app/build.gradle.kts)。

[下载最新版](https://github.com/yuyehk/hongguoTV/releases/latest) · [Actions 打包记录](https://github.com/yuyehk/hongguoTV/actions/workflows/android-release.yml)

## v0.11.29 选集切季与搜索

- 播放时打开选集，在上方选季，再选集号开始播放。关掉面板会回到原来的集数和暂停状态。只有一季时隐藏季号栏。
- 搜索先显示首批结果，再补充同系列剧集。短时间内重复搜索会复用有效的首屏和联想词。翻页、切换关键词或取消搜索时，会丢弃过期的补充结果。
- 修复部分电视的硬解黑屏、海报不显示和遥控器返回失灵。缺少可用的软件解码器时，可直接切换解码方式。
- 在部分电视无法创建登录密钥时增加兼容处理。保存前先校验新登录数据，沿用原有账号和观看记录。

## v0.11.28 触屏与旋转

- 播放时长按画面切到 2 倍速，松手恢复之前的倍速。轻点画面打开或收起菜单。遥控器长按右键仍使用原来的设置。
- 开启系统自动旋转后，竖拿手机即可竖屏看剧。转屏保留播放进度、暂停状态和待播的下一集。普通电视保持横屏。
- 登录二维码随窗口大小调整，转屏时可继续扫同一张码。

## v0.11.11 功能记录

- 原生取流返回空响应时，当前播放页自动切到内嵌官网播放器，继续播放同一集。方向键移动光标，确认键点击，返回键回到红果 TV 原生页面。

- 播放接入当前五头签名与 video_tab 取流，前台播放及下一集预载复用匿名设备身份；格式异常可有界回退，不可用模型可在重试时重新获取。
- 修复预载等待或暂停期间的分段连接整体超时，支持恢复读取；实际网络读取超时和关闭取消仍生效。
- 片源只返回固定的 ByteVC2 文件时，向同一片源请求一次兼容编码。已验证《祁教授，借个婚可好》第一集可取得标准 H.265 资源。
- 修复选集面板丢弃已预载下一集、未预载切集提前清空画面的问题；慢网等待保留上一帧并暂停旧集声音，保留正确的播放意图、定时停止和错误提示。
- 右上角未登录显示“登录”，登录后显示头像；头像菜单统一提供云端记录、刷新、退出、新增、切换与管理账号，最多保存 10 个账号。
- 使用 Android Keystore 加密账号；保留旧登录态迁移，并隔离不同账号的云端记录与待上传进度。
- 保留单播放器换集预加载、自动连播和手动下一集优化，以及本机收藏、观看进度、定时停止和异常提示。
- 打开应用时后台检查公开 Releases，临时网络故障会重试一次，播放中发现新版会等到回首页再提示。「工具」可手动检查或查看上次检查结果。下载安装前会校验 SHA-256、包名、版本和签名。
- 保留之前移植的片源、搜索、预约、评论、外观、备份等功能。

详见 [0.11.2 换集修复说明](kotlin-tv/EPISODE_TRANSITIONS_0_11_2.md)、[多账号说明](kotlin-tv/MULTI_ACCOUNT.md)、[完整功能说明](kotlin-tv/FEATURE_COMPLETION.md)、[功能移植说明](kotlin-tv/FEATURE_PORT.md)。

## 构建与验证

使用 JDK 17、Android SDK 36、项目自带 Gradle wrapper：

```sh
./kotlin-tv/gradlew -p kotlin-tv :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Windows 使用 `kotlin-tv\gradlew.bat`。Release 签名需要自行配置私有 `keystore.properties`；仓库不包含原安装包的签名私钥或任何登录数据。

仓库 Actions 从源码测试并编译未签名 Release，原证书签名在维护者本机完成；校验后的安装包再通过发布任务进入 Releases。Actions 的 unsigned artifact 不能直接安装。流程见 [GitHub 打包与发布](docs/GITHUB_RELEASE.md)。

0.11.1 交付时已完成 272 项 core 单元测试、199 项 app 单元测试及 21 项 Android 14 模拟器运行测试；另已验证原签名覆盖升级及最终 Release 的公开剧集播放。账号操作使用合成身份验证，尚未进行真实账号授权或实体电视验收。参见 [验证摘要](docs/releases/0.11.1/verification.json)。

## 来源与许可

基于 [N3urda/hongguoTV](https://github.com/N3urda/hongguoTV) 定制，保留 GPL 许可及上游归属。移植来源与组件声明见 [NOTICE](kotlin-tv/NOTICE.md) 和仓库 [LICENSE](LICENSE)。
