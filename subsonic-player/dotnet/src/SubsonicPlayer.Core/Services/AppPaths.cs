using System;
using System.IO;

namespace SubsonicPlayer.Services;

/// <summary>
/// 统一解析应用数据目录（配置 / 凭据 / 曲库 / 缓存 / 日志都落在同一个目录）。
///
/// <para><b>绿色版（便携）</b>：当 exe 同目录存在 <c>portable.flag</c> 或 <c>data\</c> 子目录时，
/// 数据目录 = <c>&lt;exe 同目录&gt;\data\</c> —— 配置随包走，复制/移动整个文件夹即可换机，
/// 重新打包也不会把它清掉（见 publish-*.ps1 的「保留 data」逻辑）。</para>
/// <para>否则回退到传统位置 <c>%APPDATA%\subsonic-player\</c>（开发/免安装默认）。</para>
/// </summary>
public static class AppPaths
{
    /// <summary>便携标记文件名（放在 exe 同目录，存在即启用绿色版数据目录）。</summary>
    public const string PortableFlagName = "portable.flag";

    /// <summary>绿色版数据子目录名（exe 同目录下）。</summary>
    public const string PortableDataDirName = "data";

    private static string? _dataDirectory;

    /// <summary>应用数据目录（settings.json / secret.key / library.db / 缓存 / 日志都放这里）。</summary>
    public static string DataDirectory => _dataDirectory ??= Resolve();

    /// <summary>系统用户数据目录（未启用绿色版时的回退位置）。</summary>
    public static string RoamingAppData =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "subsonic-player");

    /// <summary>绿色版数据目录（exe 同目录下的 data\）。</summary>
    public static string PortableDataDirectory =>
        Path.Combine(AppContext.BaseDirectory, PortableDataDirName);

    /// <summary>当前是否处于绿色版（便携）模式。</summary>
    public static bool IsPortable =>
        string.Equals(DataDirectory, PortableDataDirectory, StringComparison.OrdinalIgnoreCase);

    private static string Resolve()
    {
        // 绿色版（便携）：exe 同目录有 portable.flag 或 data\ ⇒ 数据随包走。
        // 用「文件/目录存在」而非「可写探测」判断：显式、可预期，不会因目录权限意外改行为。
        if (File.Exists(Path.Combine(AppContext.BaseDirectory, PortableFlagName)) ||
            Directory.Exists(PortableDataDirectory))
            return PortableDataDirectory;

        return RoamingAppData;
    }
}
