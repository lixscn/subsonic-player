using System.IO.Compression;
using System;
using System.IO;
using System.Threading;
using System.Threading.Tasks;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace SubsonicPlayer.Services;

/// <summary>Windows 绿色版的签名增量更新：校验 RSA 清单 → 下载覆盖包 → 解包暂存 → 退出后由独立 PowerShell 更新器替换并重启。</summary>
public sealed class AutoUpdateService
{
    public const string CurrentVersion = "1.3.0";
    private const string PublicKeyPem = "MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAqjutD5FGe2IVNRLFNPv5E6NCRhSbTIouHo6MsOetHfLXnx7PGKKvfR3H7TDEhMHnMb+eqdfQURdHNPrXoPpM4f4Zw2qCXQPa25fgF6ovNIT9Lez/Hyy45GNH/s39JmqWLtOCwuscgxZIjvLB2qNeTp5IA/xeKsaUR6DKnNjIMCLvmk1m6GOzjXwcZx9h9NWUh+B+gBulcBQHAb+j9lmZBmodQl18TUl1PbSojOWoASrPo1EydLjxTgcWysNJRnMWD1qlE91p3HHfi5c5nL+9Oj3m9saHe0pnHS3Irg3TsuhW+zKdmoLL1jLzU3vTvz7pViQbHIx3UaEUQsw+u9TfzQTjyF3WLYkEHAIIXT6d3wtUgEx0xPBoU/BE27wsmRSuaeeYawPiPrrp9+ZieTkr77qGsoAeT0LjQ2aBgCJmba4Cmykw9S8u41sos+tth1NkO9H2nBuC9RHzFOD1kFs6xgVgtH7pRkvd8dhUhCtTFYDb9s6sKhmgvLGObub2GCahAgMBAAE=";
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromMinutes(10) };
    private static readonly string[] UpdateSources =
    {
        "https://github.com/lixscn/subsonic-player/releases/latest/download/",
        "https://www.lixs.fun/updates/"
    };

    public sealed record UpdateReady(string Version, string StageDir, string Mode, long DownloadedBytes);

    public static byte[]? VerifyEnvelope(byte[] raw, out string payloadText)
    {
        payloadText = "";
        using var env = JsonDocument.Parse(raw);
        var r = env.RootElement;
        if (r.GetProperty("keyId").GetString() != "xingyu-release-2026-rsa3072") throw new CryptographicException("未知发布密钥");
        var payload = Convert.FromBase64String(r.GetProperty("payload").GetString()!);
        var sig = Convert.FromBase64String(r.GetProperty("signature").GetString()!);
        using var rsa = RSA.Create();
        rsa.ImportSubjectPublicKeyInfo(Convert.FromBase64String(PublicKeyPem), out _);
        if (!rsa.VerifyData(payload, sig, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1)) throw new CryptographicException("更新清单签名无效");
        payloadText = Encoding.UTF8.GetString(payload);
        return payload;
    }

    public async Task<UpdateReady?> CheckAndStageAsync(string currentVersion = CurrentVersion, CancellationToken ct = default, string? cacheRoot = null, string[]? sources = null)
    {
        if (!OperatingSystem.IsWindows()) return null;
        JsonDocument? doc = null;
        string? verifiedBase = null;
        Exception? last = null;
        foreach (var candidate in sources ?? UpdateSources)
        {
            try
            {
                var basis = candidate.TrimEnd('/') + "/";
                byte[] envelope = await Http.GetByteArrayAsync(basis + "xingyu-windows-manifest.json", ct);
                VerifyEnvelope(envelope, out var text);
                doc = JsonDocument.Parse(text); verifiedBase = basis; break;
            }
            catch (Exception ex) when (ex is HttpRequestException or TaskCanceledException or IOException or InvalidDataException or JsonException or CryptographicException)
            { last = ex; }
        }
        if (doc is null || verifiedBase is null) throw last ?? new InvalidDataException("官方更新源不可用");
        using var _ = doc;
        var meta = doc.RootElement;
        if (meta.GetProperty("platform").GetString() != "windows") throw new InvalidDataException("平台不匹配");
        var target = Version.Parse(meta.GetProperty("versionName").GetString()!);
        if (target <= Version.Parse(currentVersion)) return null;
        var artifact = meta.GetProperty("artifact");
        bool delta = false;
        JsonElement chosen = artifact;
        if (meta.TryGetProperty("delta", out var deltaEl) && deltaEl.GetProperty("algorithm").GetString() == "windows-overlay-zip-v1"
            && deltaEl.GetProperty("fromVersionName").GetString() == currentVersion)
        { chosen = deltaEl; delta = true; }
        var relative = chosen.GetProperty("url").GetString()!;
        var url = verifiedBase + relative.Substring(relative.LastIndexOf('/') + 1);
        var cache = Path.Combine(cacheRoot ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "XingyuMusicUpdater"), meta.GetProperty("versionName").GetString()!);
        Directory.CreateDirectory(cache);
        var archive = Path.Combine(cache, delta ? "overlay.zip" : "full.zip");
        byte[] bytes;
        try { bytes = await Http.GetByteArrayAsync(url, ct); }
        catch (Exception ex) when (ex is HttpRequestException or TaskCanceledException or IOException)
        {
            // GitHub 资产 CDN 失败时回退同目录的官网镜像；仍使用刚验签的摘要，不降低校验强度。
            if (!verifiedBase.Contains("github.com", StringComparison.OrdinalIgnoreCase)) throw;
            bytes = await Http.GetByteArrayAsync(UpdateSources[1] + relative.Substring(relative.LastIndexOf('/') + 1), ct);
        }
        if (bytes.LongLength != chosen.GetProperty("size").GetInt64()) throw new InvalidDataException("更新包长度不符");
        if (Convert.ToHexString(SHA256.HashData(bytes)).ToLowerInvariant() != chosen.GetProperty("sha256").GetString()) throw new InvalidDataException("更新包摘要不符");
        await File.WriteAllBytesAsync(archive, bytes, ct);
        var stage = Path.Combine(cache, "stage");
        if (Directory.Exists(stage)) Directory.Delete(stage, true);
        Directory.CreateDirectory(stage);
        using (var zip = ZipFile.OpenRead(archive))
        {
            foreach (var e in zip.Entries)
            {
                if (e.FullName.EndsWith("/")) continue;
                var rel = e.FullName.Replace('/', Path.DirectorySeparatorChar);
                var dest = Path.GetFullPath(Path.Combine(stage, rel));
                if (!dest.StartsWith(Path.GetFullPath(stage) + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase)) throw new InvalidDataException("压缩包路径越界");
                Directory.CreateDirectory(Path.GetDirectoryName(dest)!);
                e.ExtractToFile(dest, true);
            }
        }
        if (!File.Exists(Path.Combine(stage, "SubsonicPlayer.exe")) || !File.Exists(Path.Combine(stage, "SubsonicPlayer.dll"))) throw new InvalidDataException("更新包不是完整 Windows 客户端");
        return new UpdateReady(meta.GetProperty("versionName").GetString()!, stage, delta ? "delta" : "full", bytes.LongLength);
    }

    /// <summary>由运行中的新版本调用：写独立更新脚本并启动；脚本等父进程真正退出后覆盖文件并重启。</summary>
    public void LaunchInstaller(UpdateReady ready, string appDir, string exeName = "SubsonicPlayer.exe")
    {
        var script = Path.Combine(Path.GetDirectoryName(ready.StageDir)!, "apply-update.ps1");
        var ps = """
param([int]$ParentPid,[string]$AppDir,[string]$StageDir,[string]$ExeName)
try { Wait-Process -Id $ParentPid -Timeout 180 -ErrorAction SilentlyContinue } catch { }
Start-Sleep -Milliseconds 700
$root = (Resolve-Path -LiteralPath $StageDir).Path.TrimEnd('\')
Get-ChildItem -LiteralPath $root -Recurse -File | ForEach-Object {
    $rel = $_.FullName.Substring($root.Length).TrimStart('\')
    $dest = Join-Path $AppDir $rel
    $dir = Split-Path -Parent $dest
    if (-not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    Copy-Item -LiteralPath $_.FullName -Destination $dest -Force
}
Start-Process -FilePath (Join-Path $AppDir $ExeName) -WorkingDirectory $AppDir
""";
        File.WriteAllText(script, ps, new UTF8Encoding(true));
        var psi = new System.Diagnostics.ProcessStartInfo("powershell.exe",
            $"-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File \"{script}\" -ParentPid {Environment.ProcessId} -AppDir \"{Path.GetFullPath(appDir)}\" -StageDir \"{ready.StageDir}\" -ExeName \"{exeName}\"")
        { UseShellExecute = false, CreateNoWindow = true };
        System.Diagnostics.Process.Start(psi);
    }
}
