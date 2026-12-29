# 版本与修改说明

本文件记录本 fork 相对上游 `coolwuzizai/maidong-ktv` 的定制修改、版本规则与构建方式。

## 版本号规则

`versionName` 固定使用**三段式** `x.y.z`：

| 段 | 含义 | 示例 |
|---|---|---|
| `x.y`（前两位） | **正式 release 版本**，对应 GitHub Release 名称与标签 `v<x>.<y>` | `1.1` → Release `1.1` / tag `v1.1` |
| `z`（第三位） | **本地 debug 版本序号**，仅用于本地调试迭代，不发布 Release | `1.1.1`、`1.1.2` … |

规则细则：

- 正式 release 固定 `z = 0`，即 `1.1` → `versionName 1.1.0`；`versionCode` 单调递增（当前 `2`）。
- 本地 debug 迭代递增第三位（`1.1.1`、`1.1.2` …），不打 release 标签、不上传 Release 附件；debug 构建使用 `applicationIdSuffix ".qa"`，可与正式版共存。
- 更换前两位才意味着新的正式版本（如 `1.2` → `1.2.0`），此时第三位归零重新计数。
- 运行日志头部与「设置 → 运行日志」导出的状态快照均会记录 `BuildConfig.VERSION_NAME` 与 `versionCode`，便于核对设备上实际运行的版本。

## 1.1（正式 release，versionName `1.1.0`）

本次为 fork 后的首个正式版本，包含以下定制修改。上游原有功能、资源与 `LICENSE` 授权条款均未改动。

### 运行日志导出（dump）

- 新增 `RuntimeLog.kt`：内存环形缓冲最近 3000 条日志（同时转发 logcat）、状态快照、logcat 采集（最多 1500 行、6 秒超时）、日志文件轮转（保留最近 10 个）。
- 导出路径 `/storage/emulated/0/MaidongKTV/logs/`，文件名带应用标识：`MaidongKTV-runtime-<时间戳>.log`、`MaidongKTV-crash-<时间戳>.log`。
- 「设置 → 运行日志」条目提供「导出」按钮，弹窗显示完整路径与大小并支持「分享」（FileProvider）。
- `KtvApplication.kt` 包装默认异常处理器，未捕获异常时另写崩溃日志，保留原有崩溃处理行为。
- 启动流程关键节点（权限、曲库初始化开始/成功/失败、超时进首页、导出触发）与所有非焦点按键均写入日志；快照含曲库清单源、原伴唱、车载蓝牙、列表打乱等状态。

### 曲库初始化失败后的兜底

- 原实现失败时永久停留在加载遮罩；现在显示 10 秒倒计时后自动进入首页，期间按确认键/返回键/点击遮罩可立即跳过，成功初始化会取消倒计时。
- 看门狗由固定 120 秒改为**连续 180 秒无下载进展**才判失败，避免约 925MB 的正常下载被误判。
- 遮罩提示精简为「曲库初始化失败（原因请在 设置 → 运行日志 中导出查看）」，完整原因写入日志，避免 TV 上文字溢出。

### 曲库多源引导（`DatabaseBootstrapper.kt` 重写）

上游默认曲库源（Gitee raw）在部分网络环境下 TLS 握手被重置，且其 gzip 分片清单与客户端格式不兼容、分片 404。修复：

- **以整个源为单位回退**：自定义源 → GitHub 镜像 → Gitee 作者源；每源依次执行 清单获取 → 格式校验 → 首分片 HEAD 探测 → 下载合并校验安装，任一环失败即清理临时文件换下一个源。
- 兼容两种清单格式：version 2 的 `size`/`sha256`/`chunks`，以及 gzip 分片的 `compressed_size`/`files`/`md5`。
- 清单与分片分别重试（5 次、退避），确定性 4xx 快速跳过；分片 md5 校验、合并、解压、SHA-256 复核；`Accept-Encoding: identity` 避免二进制被自动解压破坏校验。
- `gradle.properties` 新增 `GITHUB_DATABASE_MANIFEST_URL`，`app/build.gradle` 注入对应 `BuildConfig` 字段；「设置 → 数据设置 → 曲库下载地址」可填自定义 manifest（分片需同目录）。
- 「曲库 → 更新」「重置数据库」改为真正重新引导下载（原来只是重新打开本地库）；源选择、每次重试、失败明细、安装完成全部写入运行日志。

### 车载蓝牙 / 方向盘媒体按键

- 新增 `MediaButtonDispatcher.kt`（统一归一化、300ms 去重、重复投递）与 `MediaButtonReceiver.kt`，并在 `AndroidManifest.xml` 注册；激活平台 `MediaSession` 指定媒体按钮接收器。
- 映射：**向下拨 → 切歌（下一首）**、**向上拨 → 上一首**；兼容 `MEDIA_NEXT`/`MEDIA_PREVIOUS`/`MEDIA_FAST_FORWARD`/`MEDIA_REWIND`/`MEDIA_SKIP_*`，播放/暂停支持 `MEDIA_PLAY_PAUSE`/`MEDIA_PLAY`/`MEDIA_PAUSE`/`HEADSETHOOK`。
- 前台直接回调 Activity，后台通过 `singleInstance + SINGLE_TOP` 的 `onNewIntent` 唤起执行。
- 「设置 → 播放设置」新增「车载蓝牙切歌键」（默认开）与「蓝牙方向键切歌」（默认关，避免占用遥控器上下焦点键），均持久化。

### 待唱列表打乱

- 顶栏、全屏控制层、已点页新增「打乱」按钮（`activity_main.xml` 增加 `btn_top_shuffle`，复用 `ic_random` 图标）：Fisher–Yates 随机重排待唱列表，**保留当前正在播放的歌曲在队首**；结果与原文相同时强制错位，少于 2 首待唱则提示无需打乱。
- 「设置 → 播放设置 → 随机打乱切歌」开关（持久化）：开启后立即打乱一次，之后每次切歌（含自动播完）重新洗牌剩余待唱并随机选下一首；关闭后恢复顺序播放且保留已打乱顺序。
- 随机模式下「当前 / 下一首」提示显示「随机」，顶栏按钮显示「随机·开」；手机端遥控新增 `/cmd?a=shuffle`，`/status` 返回 `shufflePlay` 字段。

### 原唱 / 伴唱

- 曾尝试按曲库 `accomp` 字段统一左右声道解析，实测在该设备/片源上声道选择不生效，导致两种模式都出原唱；**按需求完整回退到上游原始音频切换链路**（自动模式优先 `selectAudioTrack`，失败且 `accomp > 0` 时才走 `applyChannelByAccomp`），删除新增解析器与「左右声道反转」设置项。
- 保留与音频路径无关的修正：顶栏、全屏、控制层按钮文字统一为动作标签并同步刷新（`textVocalMode` 由恒 null 的 `val` 改为可写 `var`），以及 `applyChannelByAccomp` 中 `status?.setText(...)` 的空安全处理。

### 其它

- `KtvStore.kt`：新增蓝牙媒体键、蓝牙方向键、随机打乱切歌等状态的持久化。
- 运行日志快照新增「车载蓝牙」「列表打乱」「曲库清单源」等状态行。

## 构建与签名

```bash
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME
sh gradlew assembleRelease --no-daemon
# 产物：app/build/outputs/apk/release/app-release.apk
```

- 需要 JDK 17、Gradle 8.13（wrapper 自带）、Android SDK `platforms;android-35` 与 `build-tools;35.0.0`。
- `release` 使用 `signingConfigs.release`，签名文件为 `../../ktv_keystore.jks`（相对 `app/` 目录，即仓库所在目录的上级），别名 `ktv`、口令见 `app/build.gradle`。**该密钥未包含在仓库中**，自行构建需放置同名密钥或修改签名配置；本 fork 发布的 APK 使用自签名密钥，与上游官方版本签名不同，覆盖安装前需卸载旧版。
- `release` 已启用 R8 混淆与资源压缩；APK 内仅含 `armeabi-v7a` 架构的 IJK 播放器 so 库，适用于 32 位 ARM 兼容的 Android TV / 横屏点歌设备。
- 曲库首次启动需下载约 925MB；若内置镜像不可达，在「设置 → 数据设置 → 曲库下载地址」填入自建 manifest（分片同目录），并用「设置 → 运行日志」导出查看逐源失败原因。

## 授权

沿用根目录 [LICENSE](./LICENSE)：**禁止任何形式的商业使用**（售卖、预装、收费支持等），仅限个人学习与交流。
