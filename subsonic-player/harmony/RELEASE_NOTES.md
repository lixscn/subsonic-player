# Subsonic Player for HarmonyOS v1.0.0

原生 HarmonyOS NEXT 客户端首个公开版本。源码以 MIT 协议开源，官网与 GitHub Releases 直接提供已签名安装包，无需等待应用市场审核。

## 下载文件

- `SubsonicPlayer-harmony-1.0.0-release-signed.hap`：已用华为发布证书与 Profile 签名的安装包，适合已开启开发者模式的兼容设备通过 `hdc` 安装。
- `SubsonicPlayer-harmony-1.0.0-release-signed.app`：同一构建的正式发布包，供归档或后续提交应用市场使用。
- `SHA256SUMS.txt`：上述两个文件的 SHA-256 校验值。

## 功能

- 纯 ArkTS / ArkUI / Stage 模型原生界面，不使用 WebView、CEF 或 Android 兼容层。
- 使用 `@kit.NetworkKit` 访问用户自行填写的 Subsonic / OpenSubsonic 服务；内网优先，失败自动回退外网。
- 发现页、专辑曲库、歌曲搜索、互联网电台、队列与整张专辑点播。
- `@kit.MediaKit` AVPlayer 音频流播放；`@kit.AVSessionKit` 系统播控与后台音频长时任务。
- OpenSubsonic 同步歌词高亮滚动，兼容旧版 LRC 与纯文本歌词。
- 深色原生界面适配手机与平板；Preferences 仅在本机保存服务器配置。
- 修复冷启动配置未绑定网络客户端的问题，首启自动连接并在失败时重建客户端重试。

## 兼容性与安装

- 版本：`1.0.0（1000000）`，包名 `fun.lixs.subsonic.player`。
- 目标 HarmonyOS 6.0.1（API 21），发布 Profile 最低兼容 API 12；支持手机和平板。
- 已在 HUAWEI Mate 60 Pro 真机验证安装、冷启动、曲库加载、音频播放与同步歌词。
- 已在 MatePad Pro 13 模拟器验证横屏界面、曲库加载与音频播放。

### 使用 hdc 安装 HAP

1. 在兼容 HarmonyOS 设备上开启开发者模式与 USB 调试，连接电脑并信任该电脑。
2. 安装与设备系统匹配的 DevEco Studio / HarmonyOS SDK，使用其中的 `hdc`。
3. 解压下载包并校验 `SHA256SUMS.txt`，然后执行：

```powershell
hdc install -r .\SubsonicPlayer-harmony-1.0.0-release-signed.hap
hdc shell aa start -a EntryAbility -b fun.lixs.subsonic.player
```

4. 首次启动进入「设置 → 音乐服务器」，填写服务器地址、用户名和密码并点击「保存并连接」。

> 这是官网直接分发的已签名 HAP，不是应用市场安装包。HarmonyOS 零售设备可能限制侧载或要求开发者模式；若系统策略拒绝安装，请使用兼容的开发者设备或等待应用市场上架。应用不上传任何服务器凭据或曲库数据到第三方。

## 校验值

```text
APP SHA-256  881fd08839f80bef845e7a66ed53659604307c8af250dc0e0b26003752990b29
HAP SHA-256  b5e65af986836ea2be59b81560fb655ea5a0aa74ae1580d1d3d384d5bb1becf4
```

## 源码

源代码位于同一仓库的 `subsonic-player/harmony/`，包含 ArkTS 页面、Subsonic API、AVPlayer/AVSession 控制器与正式构建脚本。仓库不包含签名私钥或账号令牌。

---

First public release of the native HarmonyOS NEXT client, built with ArkTS / ArkUI, AVPlayer and AVSession. Source code is open under the MIT license. The ZIP contains the signed HAP and APP packages plus checksums. Install the HAP on a developer-enabled compatible HarmonyOS device with `hdc install -r <file>.hap`; retail sideloading policies may apply. The app is not yet published on AppGallery.
