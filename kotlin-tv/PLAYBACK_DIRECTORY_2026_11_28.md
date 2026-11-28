# v0.11.18：完整分集目录恢复

2026-11-28 按用户要求完成本地测试后，获授权发布32 / 0.11.18-android14-transitions。本轮不操作电视，不修改设备网络或账号数据。发布包由GitHub Actions从源码构建，再使用原证书在本地签名；实际源码提交、构建记录与产物摘要以Release附带的build-verification.json、SHA256SUMS和发布说明为准。

## 故障与修复

已发布v0.11.17在本机仍能取得《全球死考》第七季第1集的真实播放模型，但正常详情入口先报“分集数据异常”。原因是官网虽然声明155集，`vid_list`只返回3个`v1_`混淆ID。直接取流成功不代表详情、选集和正常播放入口正常。

参考 [N3urda/hongguoTV 615b0c5](https://github.com/N3urda/hongguoTV/commit/615b0c5b5e3fc5202512da6c279ba4498736bbea) 的目录修复：网页目录混淆、缺失、重复或少于已发布数量时，使用现有浏览签名读取 App 完整目录接口。保持官网元信息、数字集号与原顺序，拒绝缺失或坏条目；没有把混淆ID传给播放器，也不把3集预览视为全剧。

目录请求仅两个固定域名，各10秒调用上限，取消后不尝试备用；不登录账号或注册播放设备，不自动跟随跳转或重试连接。按我方现有RequestScope适配，未移植上游全局deadline机制。

仅目录访问和解析有生产行为变化。Media3、SDK取流、预加载、手机菜单、账号、观看记录与更新器源码保持不变。旧记录按原数字episodeId定位，目录不会排序或过滤后重排索引。

## 已完成验证

- 修复前定向回归10项中9失败；修复后10项全部通过。
- 全量Core366 / App213，0失败、错误或跳过；Debug Lint0错误、75警告。
- 修复后的生产ContentRepository真实读取155个数字ID，前两集精确为7707465250475346969 / 7707465250475363353，与旧历史使用的ID一致。
- 本地隔离debug/androidTest APK构建成功；真实目录和原生整集验收已通过，结果见下方。

本地证据位于 `.tooling/playback-recheck-20261128/`：`catalog-baseline.json`、`directory-source-comparison.json`、`catalog-candidate.json`、`local-regression.json`、`catalog-red-results.xml`、`catalog-green-results.xml`。

## 原生验收

隔离包名 `com.hongguotv.nativeapp.localrecovery01115`，API34模拟器。用例先从真实详情入口断言至少155集、全部数字且唯一、前两集ID匹配，然后调用App自身播放入口，以1倍速从00:00自然播完E1并自动续播E2超过10秒。网页/WebView、预览、测试源、拖进度和加速不计此验收。

2026-11-28 北京时间20:58:25—21:01:30执行，`OK (1 test)`，外层用时185.36秒。真实目录返回155集，断言唯一数字ID与原前两集ID后，再从00:00、1倍速启动E1。

E1时长158918ms，片尾观察位置158999ms，解码4745帧；同一ExoPlayer的预排列表发生 `DISCONTINUITY_REASON_AUTO_TRANSITION`（reason0），边界旧位置158918ms→E2位置0。E2继续播放至10161ms，293帧；持久化记录推进至E2。观察到 `Next episode queued` 与2项播放列表。本轮 `naturalPlaylistTransition=true`、`nativeEndedTransition=false`，属于播放列表自然自动切换，无需两集之间先进入STATE_ENDED。没有测量逐帧零间隙，不额外宣称完全无缝。

- 隔离App APK SHA256：`e5aa16c618c5048dadd04bee52b4ed91ff1e79bc93cadbd9c15a6a28c97f793c`。
- androidTest APK SHA256：`87ef624df68bccad057fb2c4d245baef8f34798841f03c44ef4519985bd5c456`。
- 原始播放JSON SHA256：`3490ecfe47cc34d88acb1d1c0c6088f4cc04c7acc609424ef409fdb27c8f6534`。
- 本轮证据：任务目录 `native-acceptance-20261128T124500Z/` 下的 `native-verification.json`、`live-playback-recovery.json`、`history-verification.json`、`instrumentation.txt` 和 `player-events.txt`。

测试前只删除隔离测试包中的旧验收JSON，保存其已不存在的证据，未清理用户App数据。21:01:34已关闭本轮模拟器。未操作电视或实体手机；本地新历史推进不代表电视原账号/旧历史保留已实测。
