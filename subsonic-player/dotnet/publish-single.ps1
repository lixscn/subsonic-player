# ============================================================
#  publish-single.ps1 — 单文件(托管)部署 win-x64 到 D:\tools\SubsonicPlayer
#  用法： powershell -ExecutionPolicy Bypass -File publish-single.ps1
#  说明：
#   - .NET 托管部分打成单文件 SubsonicPlayer.exe（PublishSingleFile=true）。
#   - CEF(Chromium) 原生（libcef.dll / locales / CefGlueBrowserProcess）与 BASS 原生
#     不能打进单文件（单文件自解压会让 CEF 黑屏/崩溃），故保持为 exe 旁的外置文件。
#   - WebAssets(HTML UI) 默认为 Content 外置；如需打进单文件，加 -p:IncludeAllContentForSelfExtract=true
#     （会同时自解压 BASS 等 Content，需自行验证）。
# ============================================================
param(
    [string]$TargetDir = 'D:\tools\SubsonicPlayer',
    [string]$Tfm = 'net10.0-windows10.0.19041.0',
    [string]$Rid = 'win-x64',
    # 绿色版（便携）：生成 <TargetDir>\data\ + portable.flag，服务器配置随包走；重打包不会清空已有 data\。
    [switch]$Portable
)
$ErrorActionPreference = 'Stop'

$projRoot = $PSScriptRoot          # 脚本所在目录（dotnet/）
$proj   = Join-Path $projRoot 'src\SubsonicPlayer.Cef\SubsonicPlayer.Cef.csproj'

Write-Host "== 单文件(托管)打包 ($Rid) ==" -ForegroundColor Cyan

# 先停掉正在运行的应用（避免文件被锁定、覆盖失败）
Stop-Process -Name SubsonicPlayer -Force -ErrorAction SilentlyContinue
Stop-Process -Name 'Xilium.CefGlue.BrowserProcess' -Force -ErrorAction SilentlyContinue
Start-Sleep -Seconds 2   # 等待进程释放文件句柄

# 绿色版数据目录（data\ + portable.flag）随包保存，不能被清空步骤删掉：先挪到临时目录，发布完再放回。
$portableData = Join-Path $TargetDir 'data'
$portableFlag = Join-Path $TargetDir 'portable.flag'
$keepRoot = Join-Path ([System.IO.Path]::GetTempPath()) ('sp-keep-' + [Guid]::NewGuid().ToString('N'))
$hadData = Test-Path $portableData
$hadFlag = Test-Path $portableFlag
if ($hadData -or $hadFlag) {
    New-Item -ItemType Directory -Path $keepRoot -Force | Out-Null
    if ($hadData) { Move-Item -LiteralPath $portableData -Destination (Join-Path $keepRoot 'data') -Force }
    if ($hadFlag) { Move-Item -LiteralPath $portableFlag -Destination (Join-Path $keepRoot 'portable.flag') -Force }
    Write-Host "  暂存绿色版数据：data=$hadData flag=$hadFlag" -ForegroundColor DarkGray
}

# 清空目标目录
if (Test-Path $TargetDir) { Remove-Item $TargetDir -Recurse -Force }
New-Item -ItemType Directory -Path $TargetDir -Force | Out-Null

# 自包含（非单文件）发布；CEF/BASS 原生、WebAssets 与托管 DLL 均在 exe 旁（可正常运行）。
# 注意：单文件（PublishSingleFile）会导致 CEF 初始化失败/黑屏，故不用。
& dotnet publish $proj -c Release -f $Tfm -r $Rid --self-contained true -o $TargetDir -nologo
if ($LASTEXITCODE -ne 0) { throw "dotnet publish 失败（exit=$LASTEXITCODE）" }

$exe = Join-Path $TargetDir 'SubsonicPlayer.exe'
if (-not (Test-Path $exe)) { throw "未找到 exe：$exe" }

Write-Host "`n完成：$TargetDir\SubsonicPlayer.exe" -ForegroundColor Green
Write-Host "exe 大小： $([math]::Round((Get-Item $exe).Length/1MB,1)) MB" -ForegroundColor Green
Write-Host "目录总大小： $([math]::Round((Get-ChildItem $TargetDir -Recurse -File | Measure-Object Length -Sum).Sum/1MB,1)) MB" -ForegroundColor Green

# 放回绿色版数据目录；-Portable 时确保 data\ 与 portable.flag 存在（服务器配置随包走）
if (Test-Path (Join-Path $keepRoot 'data')) { Move-Item -LiteralPath (Join-Path $keepRoot 'data') -Destination $portableData -Force }
if (Test-Path (Join-Path $keepRoot 'portable.flag')) { Move-Item -LiteralPath (Join-Path $keepRoot 'portable.flag') -Destination $portableFlag -Force }
if ($Portable) {
    if (-not (Test-Path $portableData)) { New-Item -ItemType Directory -Path $portableData -Force | Out-Null }
    if (-not (Test-Path $portableFlag)) { New-Item -ItemType File -Path $portableFlag -Force | Out-Null }
    Write-Host "绿色版（便携）：数据目录 $portableData（服务器配置随包走）" -ForegroundColor Green
}
if (Test-Path $keepRoot) { Remove-Item $keepRoot -Recurse -Force -ErrorAction SilentlyContinue }
