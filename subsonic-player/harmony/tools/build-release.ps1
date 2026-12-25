# Build and sign a HarmonyOS AppGallery upload package using Huawei release materials.
# Usage: powershell -NoProfile -ExecutionPolicy Bypass -File harmony\tools\build-release.ps1
# Materials: D:\tools\harmony-signing (override -SigningDir). Private keys are never written to the repo.
param(
    [string]$DevEco = 'D:\tools\DevEco Studio',
    [string]$SigningDir = 'D:\tools\harmony-signing',
    [string]$ProfileName = 'SubsonicPlayer-Release.p7b',
    [ValidateSet('default','website')]
    [string]$Product = 'default'
)
$ErrorActionPreference = 'Stop'
$harmony = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$appJson = Get-Content -LiteralPath (Join-Path $harmony 'AppScope\app.json5') -Raw -Encoding UTF8
$versionName = [regex]::Match($appJson, '"versionName"\s*:\s*"([^"]+)"').Groups[1].Value
$versionCode = [regex]::Match($appJson, '"versionCode"\s*:\s*(\d+)').Groups[1].Value
if (-not $versionName -or -not $versionCode) { throw 'Cannot read versionName/versionCode from AppScope\app.json5' }
$artifactBase = if ($Product -eq 'website') { "XingyuMusic-harmony-$versionName-website-sideload" } else { "SubsonicPlayer-harmony-$versionName-appgallery" }
$credPath = Join-Path $SigningDir 'signing-secrets.json'
$profilePath = Join-Path $SigningDir $ProfileName
$certPath = Join-Path $SigningDir 'SubsonicPlayer-Release.cer'
$hvigor = Join-Path $DevEco 'tools\hvigor\bin\hvigorw.bat'
$java = Join-Path $DevEco 'jbr\bin\java.exe'
$signTool = Join-Path $DevEco 'sdk\default\openharmony\toolchains\lib\hap-sign-tool.jar'
foreach ($p in @($credPath, $profilePath, $certPath, $hvigor, $java, $signTool)) {
    if (-not (Test-Path -LiteralPath $p)) { throw "Missing signing material or build tool: $p" }
}
$cred = Get-Content -LiteralPath $credPath -Raw -Encoding UTF8 | ConvertFrom-Json
$keystore = if ([IO.Path]::IsPathRooted($cred.keystoreFile)) { $cred.keystoreFile } else { Join-Path $SigningDir $cred.keystoreFile }
if (-not (Test-Path -LiteralPath $keystore)) { throw "Release keystore not found: $keystore" }

# 1. Let DevEco hvigor compile and pack unsigned release artifacts.
$env:DEVECO_SDK_HOME = Join-Path $DevEco 'sdk'
$env:NODE_HOME = Join-Path $DevEco 'tools\node'
$env:JAVA_HOME = Join-Path $DevEco 'jbr'
$env:PATH = "$DevEco\tools\hvigor\bin;$DevEco\tools\node;$DevEco\tools\ohpm\bin;$env:PATH"
Push-Location $harmony
try {
    & $hvigor clean assembleApp --mode project -p product=$Product -p buildMode=release --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "hvigor release build failed (exit $LASTEXITCODE)" }
} finally { Pop-Location }

$unsignedApp = Join-Path $harmony "build\outputs\$Product\harmony-$Product-unsigned.app"
if (-not (Test-Path -LiteralPath $unsignedApp)) { throw "Unsigned .app not found: $unsignedApp" }
$dist = Join-Path $harmony 'dist'
$work = Join-Path $dist 'work'
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
New-Item -ItemType Directory -Force -Path $work | Out-Null

# 2. Extract the exact inner HAP from the unsigned .app and sign it with hap-sign-tool.
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$innerUnsigned = Join-Path $work 'entry-default-unsigned.hap'
$zip = [IO.Compression.ZipFile]::OpenRead($unsignedApp)
try {
    $innerEntry = $zip.GetEntry('entry-default.hap')
    if ($null -eq $innerEntry) { throw 'entry-default.hap is missing from unsigned .app' }
    $signedInput = Join-Path $work 'entry-default-unsigned.hap'
    [IO.Compression.ZipFileExtensions]::ExtractToFile($innerEntry, $signedInput, $true)
} finally { $zip.Dispose() }

$innerSigned = Join-Path $work 'entry-default-signed.hap'
$signHapArgs = @('-jar', $signTool, 'sign-app', '-mode', 'localSign',
    '-keyAlias', $cred.keyAlias, '-keyPwd', $cred.keyPassword,
    '-keystoreFile', $keystore, '-keystorePwd', $cred.keystorePassword,
    '-signAlg', 'SHA256withECDSA', '-appCertFile', $certPath, '-profileFile', $profilePath,
    '-inFile', $innerUnsigned, '-outFile', $innerSigned, '-compatibleVersion', '12', '-signCode', '1')
& $java @signHapArgs
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $innerSigned)) { throw 'Signing the release HAP failed.' }

# 3. Replace the inner HAP in a copy of the .app archive, preserving the other members.
$outerUnsigned = Join-Path $work "$artifactBase-unsigned.app"
$signedBytes = [IO.File]::ReadAllBytes($innerSigned)
$srcZip = [IO.Compression.ZipFile]::OpenRead($unsignedApp)
try {
    $outFs = [IO.File]::Open($outerUnsigned, [IO.FileMode]::Create)
    $dstZip = New-Object IO.Compression.ZipArchive($outFs, [IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($entry in $srcZip.Entries) {
            $isHap = ($entry.FullName -eq 'entry-default.hap')
            $level = if ($isHap) { [IO.Compression.CompressionLevel]::Optimal } else { [IO.Compression.CompressionLevel]::NoCompression }
            $newEntry = $dstZip.CreateEntry($entry.FullName, $level)
            $newEntry.LastWriteTime = $entry.LastWriteTime
            $outStream = $newEntry.Open()
            try {
                if ($isHap) {
                    $outStream.Write($signedBytes, 0, $signedBytes.Length)
                } else {
                    $inStream = $entry.Open()
                    try { $inStream.CopyTo($outStream) } finally { $inStream.Dispose() }
                }
            } finally { $outStream.Dispose() }
        }
    } finally { $dstZip.Dispose(); $outFs.Dispose() }
} finally { $srcZip.Dispose() }

# 4. Sign the outer .app and verify both layers using the SDK's hap-sign-tool.
$finalApp = Join-Path $dist "$artifactBase-release-signed.app"
$finalHap = Join-Path $dist "$artifactBase-release-signed.hap"
$signAppArgs = @('-jar', $signTool, 'sign-app', '-mode', 'localSign',
    '-keyAlias', $cred.keyAlias, '-keyPwd', $cred.keyPassword,
    '-keystoreFile', $keystore, '-keystorePwd', $cred.keystorePassword,
    '-signAlg', 'SHA256withECDSA', '-appCertFile', $certPath, '-profileFile', $profilePath,
    '-inFile', $outerUnsigned, '-outFile', $finalApp)
& $java @signAppArgs
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $finalApp)) { throw 'Signing the release .app failed.' }

$verifyDir = Join-Path $dist 'verify'
New-Item -ItemType Directory -Force -Path $verifyDir | Out-Null
& $java -jar $signTool verify-app -inFile $finalApp -outCertChain (Join-Path $verifyDir 'app-cert-chain.cer') -outProfile (Join-Path $verifyDir 'app-profile.p7b')
if ($LASTEXITCODE -ne 0) { throw 'Outer .app signature verification failed.' }
& $java -jar $signTool verify-app -inFile $innerSigned -outCertChain (Join-Path $verifyDir 'hap-cert-chain.cer') -outProfile (Join-Path $verifyDir 'hap-profile.p7b')
if ($LASTEXITCODE -ne 0) { throw 'Inner HAP signature verification failed.' }
Copy-Item -LiteralPath $innerSigned -Destination $finalHap -Force

Write-Host 'Verified signed release artifacts:'
Write-Host "Version: $versionName ($versionCode)"
Get-Item $finalApp, $finalHap | ForEach-Object { Write-Host ("{0}  {1} bytes" -f $_.FullName, $_.Length) }
Write-Host ("APP SHA-256: " + (Get-FileHash -LiteralPath $finalApp -Algorithm SHA256).Hash.ToLower())
Write-Host ("HAP SHA-256: " + (Get-FileHash -LiteralPath $finalHap -Algorithm SHA256).Hash.ToLower())
