# 声屿音乐 · 自托管部署与客户端发布说明

声屿音乐是一套独立的自托管私人音乐库：一个 Docker 容器提供 Web 曲库、原始音频/按需转码、DLNA 与标准 Subsonic 兼容入口。Android、Windows、HarmonyOS 原生播放器仍是原客户端，**声屿只是新增的一种可选服务器类型**；原有 Navidrome、Gonic、Jellyfin、Emby、Plex、AudioStation 等接入保留。

## 1. 准备与启动（任何支持 Docker Compose 的 Linux / NAS）

1. 将本项目目录放到宿主机，例如 `/opt/xingyu`；音乐目录只读挂载，容器绝不改写源文件。
2. 创建持久目录并限制权限：`mkdir -p runtime/{covers,cache,logs} && chmod 700 runtime`。
3. 生成登录配置（不要把真实散列、口令或密钥提交到仓库）：
   ```sh
   python3 - <<'PY'
   import os,base64,hashlib,getpass
   p=getpass.getpass('Web 登录密码: ')
   salt=os.urandom(16); h=hashlib.pbkdf2_hmac('sha256',p.encode(),salt,260000)
   print('LIBRARY_PASSWORD_HASH=pbkdf2_sha256$260000$%s$%s'%(base64.b64encode(salt).decode(),base64.b64encode(h).decode()))
   print('LIBRARY_SESSION_SECRET='+base64.b64encode(os.urandom(32)).decode())
   print('LIBRARY_COMPAT_PASSWORD='+base64.b64encode(os.urandom(18)).decode())
   PY
   ```
4. 将输出写入 `runtime/web.env`（权限 `0600`）。Docker Compose 会插值 `$`，因此散列中的每个 `$` 都要写成 `$$`。`LIBRARY_COMPAT_PASSWORD` 是播放器兼容入口的独立口令，不是 Web 登录散列，也不写入仓库。
5. 编辑 `docker-compose.yml`：媒体目录指向自己的音乐文件夹；`LIBRARY_PORT` 默认 `18081`。容器使用 `network_mode: host`，因为 SSDP/DLNA 需要组播。Windows Docker Desktop 或非 Linux 环境需自行调整网络和挂载。
6. 启动并检查：
   ```sh
   docker compose up -d --build
   curl http://127.0.0.1:18081/healthz
   ```
   首次启动扫描曲库，进度在 Web 左下角与 `runtime/logs/library.log`。打开 `http://服务器IP:18081/`，使用 `admin` 和步骤 3 的 Web 密码登录。

## 2. 让其他人方便使用

- 浏览器访问 `http://服务器IP:18081/`，无需安装客户端；局域网可直接使用，跨网络建议通过 Tailscale/WireGuard 等私有网络，不建议直接暴露到公网明文 HTTP。
- 原生客户端添加服务器时，选择原有 **Subsonic / OpenSubsonic** 类型，填写 `http://服务器IP:18081`、用户名 `admin`、口令为 `LIBRARY_COMPAT_PASSWORD`；无需替换客户端、切换品牌或删除原有服务。
- 服务端兼容 Subsonic REST 1.16.1，Android/Harmony 用 JSON，Windows 用 XML；`/rest/stream` 支持 HEAD 与单段 Range 206。常见格式直出，DSF/APE 等自动按需转 FLAC 并缓存。
- 电视/音箱使用 DLNA 投送；Web、客户端与 DLNA 读同一个自有 SQLite 曲库。

## 3. 客户端发布与自动更新

**客户端更新与声屿服务完全独立。** 官方客户端只读取 `https://github.com/lixscn/subsonic-player/releases/latest/download/` 的 GitHub Releases 主源，失败时回退 `https://www.lixs.fun/updates/` 官网镜像；不得使用用户当前连接的音乐服务地址作为更新源。声屿 NAS 不再托管客户端更新。清单是 RSA-3072 / SHA-256 签名信封，发布私钥只在受控发布环境，仓库与客户端只含公钥；客户端验签后才安装。发布器生成资产后，将统一命名的资产同步到官网镜像，并推送 `client-v*` 标签由 GitHub Actions 创建独立 Release。发布命令：

```sh
# Android：优先发布旧版到新版的块级差分（只下载变化的内容块）
python3 scripts/publish_client_update.py --platform android --version 1.3.0 --version-code 10300 \
  --artifact xingyu-1.3.0.apk --baseline xingyu-0.4.1.apk --from-version 0.4.1 --from-code 5 --notes "更新说明"
# Windows：full.zip 为完整绿色版；后续发布可用 --delta-zip overlay.zip --from-version 旧版（仅覆盖变更文件）
python3 scripts/publish_client_update.py --platform windows --version 1.3.0 --version-code 0 --artifact full.zip
# HarmonyOS 官网侧载版；应用市场版不得发布到此渠道
python3 scripts/publish_client_update.py --platform harmony --version 1.3.0 --version-code 1030000 --artifact signed-sideload.hap
```

脚本通过受控发布机的 OpenSSL 签名，私钥不回传。每次发布前先保留上一版完整安装包；发布器会回放校验 Android/Harmony 差分能还原到新包摘要。GitHub Release 资产统一命名：`xingyu-<platform>-manifest.json`、`xingyu-android-1.3.0.apk`、`xingyu-android-1.3.0-from-0.4.1.delta`、`xingyu-windows-1.3.0-full.zip`、`xingyu-harmony-1.3.0.hap`；官网镜像放同一命名文件。版本号：产品版本统一为 `1.3.0`；Android `versionCode=10300`、Harmony `versionCode=1030000` 单调递增。

- **Android**：启动自动检查、下载增量并重建 APK、校验清单签名与 APK SHA-256，调起系统安装器；用户确认系统“更新”。需要系统允许安装未知应用，不是静默 Root 安装。
- **Windows**：绿色版启动自动检查，优先下载增量覆盖 ZIP；校验后解包暂存，独立 PowerShell 更新器等主程序退出后覆盖并重启。系统级安装器/商店分发可另行关闭应用内更新。
- **HarmonyOS 两版**：应用市场版关闭自更新，由华为应用市场负责升级；官网侧载版启用应用内检查、下载、验签并交系统确认安装，普通应用不能静默覆盖系统包。

鸿蒙发行构建命令（需本机 DevEco 工具链及已授权签名材料；官方市场渠道用 `default`，官网侧载渠道用 `website`，两包不得混发）：

```powershell
# 应用市场版：BuildProfile.ENABLE_SELF_UPDATE=false，不查询更新服务
powershell -NoProfile -ExecutionPolicy Bypass -File subsonic-player\harmony\tools\build-release.ps1 -Product default
# 官网侧载版：BuildProfile.ENABLE_SELF_UPDATE=true，只查询 GitHub Releases／www.lixs.fun 官方清单
powershell -NoProfile -ExecutionPolicy Bypass -File subsonic-player\harmony\tools\build-release.ps1 -Product website
```

当前公开 HarmonyOS SDK 不允许普通第三方应用直接调用系统安装器，因此侧载版完成下载、RSA 清单验签与 HAP SHA-256 后，会提示已校验文件的位置，由用户在系统文件管理／系统安装界面确认。应用市场版不得提交到侧载更新目录。

## 4. 升级与备份

- 升级服务：备份 `runtime/library.db` 与 `runtime/web.env` 后，同步代码并 `docker compose up -d --build`；媒体目录始终只读。转码缓存可重建。
- 升级发布密钥会令旧客户端拒绝新清单，不能直接轮换；应保留旧公钥验签兼容窗口或先完成客户端升级。
- 更新包下载失败、验签失败或空间不足时客户端继续使用当前版本；Windows 新文件完整覆盖后再重启。应用市场版与侧载版不可互换签名/渠道发布。
