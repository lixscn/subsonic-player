# Subsonic Player · 原生 HarmonyOS 版

原生 HarmonyOS NEXT 客户端（ArkTS / ArkUI / Stage 模型），**不是 WebView、不是 Android 兼容 APK、不使用 CEF/Electron**。

- 正式中文名称：**Subsonic 播放器**（英文资源名仍为 Subsonic Player）
- 正式 Bundle Name：**`fun.lixs.subsonic.player`**
- 当前版本：`1.0.0`（versionCode `1000000`）
- 目标 SDK：HarmonyOS 6.0.1（API 21），兼容 HarmonyOS NEXT 5.0.0（API 12）及以上
- 开发工具：DevEco Studio 26.0.1 + 自带 hvigor 6.26.22 / API 26 SDK
- 正式发布证书 / Profile：使用华为开发者中心签发给本应用的发布材料（见「签名与上架」）

## 官网直接下载

首个公开版本 `1.0.0` 通过 GitHub Releases 与官网直接分发，不依赖应用市场审核。发布压缩包位于 [`../website/downloads/SubsonicPlayer-harmony-1.0.0.zip`](../website/downloads/SubsonicPlayer-harmony-1.0.0.zip)，内含正式签名的 `.hap`、`.app`、安装说明与 SHA-256 校验值；版本说明见 [RELEASE_NOTES.md](./RELEASE_NOTES.md)。签名私钥、口令、Profile 原件与账号令牌均不进入仓库或公开压缩包。

> 官网直发的是已签名 HAP，面向已开启开发者模式的兼容设备，使用 `hdc install -r` 安装。未上架华为应用市场，零售系统可能限制侧载。

## 功能

| 模块 | 实现 |
|---|---|
| 服务器连接 | 内网地址优先，失败自动回退外网；先 `ping` 验活再提交当前线路，避免请求打到坏线路 |
| 认证与接口 | 原生 `@kit.NetworkKit` HTTP 请求 Subsonic REST：`u/p/v/c/f=json`，兼容 Subsonic / OpenSubsonic（Navidrome、Gonic 等） |
| 发现 | 最近添加专辑、随机精选歌曲、随机播放 30 首；专辑详情可查看并点播整张专辑 |
| 曲库 | 按名称排序的专辑列表、OpenSubsonic `search3` 歌曲搜索 |
| 电台 | 读取服务端的互联网电台列表（`getInternetRadioStations`），点击原生直连直播流播放 |
| 音频播放 | `@kit.MediaKit` 的 **AVPlayer** 网络流播放；播放/暂停、上一首/下一首、播完自动下一首；切歌使用 generation 隔离旧播放器的迟到回调 |
| 后台播放与系统播控 | `@kit.AVSessionKit` 的 **AVSession**：上报标题、歌手、专辑、时长、进度到播控中心/锁屏，响应系统 play/pause/next/previous/seek；`@kit.BackgroundTasksKit` 申请 `AUDIO_PLAYBACK` 长时任务 |
| 歌词 | OpenSubsonic `getLyricsBySongId` 结构化同步词 → 旧 `getLyrics` LRC → 纯文本；原生歌词列表按时间高亮并居中滚动 |
| 本地存储 | `@kit.ArkData` Preferences 保存服务器配置（位于应用沙箱，随卸载清除） |
| 网络容错 | 所有请求 20 秒读超时；内网探测 4.5 秒、外网探测 8 秒；错误在原生界面提示 |

首版不含：歌曲本地缓存/离线下载、播放列表编辑、均衡器、账号注册、第三方统计或广告。电台列表的增删改在服务端完成，本客户端负责读取与播放。

## 工程结构

```
harmony/
├─ AppScope/app.json5                  正式 bundleName / 版本 / 图标
├─ build-profile.json5                 products + 本地签名占位（不提交密钥）
├─ entry/src/main/module.json5         设备类型、后台音频、权限声明
└─ entry/src/main/ets/
   ├─ entryability/EntryAbility.ets    Stage UIAbility，注入真实 Context
   ├─ core/ApiClient.ets               Subsonic REST / 歌词解析 / 地址回退
   ├─ core/ConfigStore.ets             Preferences 配置存储
   ├─ core/PlayerController.ets        AVPlayer + AVSession + 后台长时任务
   ├─ model/Models.ets                 领域模型与 JSON DTO
   └─ pages/Index.ets                  原生 ArkUI 页面（发现/曲库/电台/设置/播放页）
```

## 编译

环境：DevEco Studio 已装（`D:\tools\DevEco Studio`），已连接 HarmonyOS 开发者模式手机。

```powershell
$dev = 'D:\tools\DevEco Studio'
$env:DEVECO_SDK_HOME = "$dev\sdk"
$env:NODE_HOME = "$dev\tools\node"
$env:PATH = "$dev\tools\hvigor\bin;$dev\tools\node;$dev\tools\ohpm\bin;$env:PATH"
cd subsonic-player\harmony

# 调试 HAP（未签名产物，用于本地测试签名）
& "$dev\tools\hvigor\bin\hvigorw.bat" assembleHap --mode module -p product=default -p module=entry@default -p buildMode=debug --no-daemon

# 仅编译未签名 release .app（正式签名见下一节脚本）
& "$dev\tools\hvigor\bin\hvigorw.bat" clean assembleApp --mode project -p product=default -p buildMode=release --no-daemon
```

在 DevEco Studio 中直接用「Open Project」打开 `subsonic-player/harmony` 也可以。

## 签名与上架（华为应用市场 / AppGallery）

1. 已在华为开发者中心创建正式应用：**Subsonic Player / `fun.lixs.subsonic.player`**。
2. 发布证书：`D:\tools\harmony-signing\SubsonicPlayer-Release.cer`（华为正式证书链，至 2029-12-21）。
3. 发布 Profile：开发者中心 `Profile → SubsonicPlayer-Release`，类型「发布」，包名 `fun.lixs.subsonic.player`，状态「生效」，至 2029-12-21。
4. 签名私钥：`D:\tools\harmony-signing\subsonicplayer-release.p12`，口令在 `signing-secrets.json`。**该目录不进入仓库，请离线备份，丢失后无法更新同一应用。**
5. 将下载的 Profile 放到 `D:\tools\harmony-signing\SubsonicPlayer-Release.p7b`，在普通 PowerShell 执行：
   `powershell -NoProfile -ExecutionPolicy Bypass -File subsonic-player\harmony\tools\build-release.ps1`
   - hvigor 先编译未签名 release `.app`；脚本不修改仓库中的签名配置，口令不写入仓库；
   - 提取 `.app` 内层 HAP，用 SDK 自带 `hap-sign-tool sign-app` 以华为发布证书/Profile 签名；
   - 替换已签名 HAP 后签外层 `.app`，再分别对两层运行 `verify-app` 验签；
   - 已验签的正式 `.app` / `.hap` 输出到 `harmony/dist/`，验签证书和 Profile 副本在 `harmony/dist/verify/`。
6. 上传到 AppGallery Connect → 我的应用 → **Subsonic Player** → 准备提交 / 软件包管理，选择 `dist/SubsonicPlayer-harmony-1.0.0-release-signed.app`。还需在网页补齐：应用介绍、截图、隐私政策 URL、隐私标签、内容分级、软著/备案等按开发者中心提示填写。

> 本地 OpenHarmony 测试证书签出的 HAP 只能用于 OpenHarmony 测试；零售 HarmonyOS 设备会返回 `fail to verify pkcs7 file`，本工程正式包必须使用上述华为发布材料签名。

## 权限与隐私

仅声明：

- `ohos.permission.INTERNET`：访问用户自行填写的音乐服务器。
- `ohos.permission.KEEP_BACKGROUND_RUNNING`（`audioPlayback`）：用户播放音乐后切后台/锁屏继续播放，界面显示系统播放通知，可随时暂停。

应用不采集通讯录、位置、相册、设备标识，不接入广告、统计或第三方 SDK；账号和密码只保存在本机应用沙箱并仅用于向用户指定服务器认证。隐私说明见 [PRIVACY.md](./PRIVACY.md)，官网上架可公开访问页见 `website/privacy-harmony.html`。

## 验证状态

- 已用 DevEco Studio 26.0.1 自带 hvigor 6.26.22 + API 26 SDK 编译通过 debug HAP 与 release `.app`。
- 已连接真机：HUAWEI Mate 60 Pro（ALN-AL80，OpenHarmony-7.0.0.111），hdc 已授权；本地 OpenHarmony 测试证书签出的包被零售系统拒绝（`fail to verify pkcs7 file`），这是测试证书不受信任，不是上架包问题。
- 正式上架 `.app` 已由华为发布证书和发布 Profile 签名，外层 `.app` 与内层 HAP 均通过 SDK `verify-app`；已上传到华为开发者中心软件包管理，平台解析合法性「已达标」。
- 应用信息已保存：中文名「Subsonic 播放器」、分类「应用 / 音乐」、主标签「音乐」、手机/平板各上传 1024px 图标、支持设备手机/平板。
- 真机实测通过（HUAWEI Mate 60 Pro）：华为调试证书/Profile 签名包安装成功；连接 NAS 的 music-tag-web 后，发现页真实曲库、专辑、同步歌词正常。修复了状态栏/手势导航区白条，并修复了 AVPlayer 不跟随 `/rest/stream` 301 的问题（改用 `/rest/stream/` 与 `format=raw`），真机点播《疯了》进度正常推进、AVPlayer 进入 prepared/playing。
- 冷启动修复：从 Preferences 恢复的服务器配置现在会重新绑定到 ApiClient；增加首帧后延迟连接及失败后重建客户端重试。真机覆盖安装后冷启动，无需手动重连即进入发现页并显示「已连接」。前台定时保活尚未完成/真机验证，当前仅保证冷启动自动连接。
- 版本信息草稿已保存：选择了 1.0.0（1000000）的已签名软件包，填写应用介绍和一句话简介「自托管音乐库原生鸿蒙播放器」。**尚未提交审核**：还需补齐截图、内容分级、隐私声明/隐私标签、备案主体与负责人手机验证码、邮箱等，见最终交付说明；通过审核前应用信息修改不会对外生效。
- 后续改为官网与 GitHub Releases 直接发布，不再等待 AppGallery 审核。手机三张竖向截图与平板三张横向截图已上传到开发者中心草稿作为备选；官网提供独立下载入口与实机/模拟器截图。
