using System;
using System.Collections.Generic;
using System.IO;
using System.Text.Json;

namespace SubsonicPlayer.Services;

/// <summary>单个歌手的手工分类标注（空 = 跟随本地自动识别）。</summary>
public sealed class ArtistTag
{
    /// <summary>chinese / western / japanese / korean / other</summary>
    public string? Language { get; set; }

    /// <summary>male / female / group / unknown</summary>
    public string? Kind { get; set; }
}

/// <summary>
/// 歌手分类的手工标注，持久化到数据目录 <c>artist-tags.json</c>。
/// 纯本地文件，不联网；绿色版随包走。
/// </summary>
public static class ArtistTagStore
{
    private static readonly object Gate = new();
    private static readonly JsonSerializerOptions Opts = new() { WriteIndented = true };

    private static string FilePath => Path.Combine(AppPaths.DataDirectory, "artist-tags.json");

    public static Dictionary<string, ArtistTag> Load()
    {
        lock (Gate)
        {
            try
            {
                if (File.Exists(FilePath))
                {
                    var json = File.ReadAllText(FilePath);
                    return JsonSerializer.Deserialize<Dictionary<string, ArtistTag>>(json,
                               new JsonSerializerOptions { PropertyNameCaseInsensitive = true })
                           ?? new Dictionary<string, ArtistTag>(StringComparer.Ordinal);
                }
            }
            catch { /* 损坏则回退空 */ }
            return new Dictionary<string, ArtistTag>(StringComparer.Ordinal);
        }
    }

    public static ArtistTag? Get(string name)
    {
        if (string.IsNullOrWhiteSpace(name)) return null;
        return Load().TryGetValue(name.Trim(), out var t) ? t : null;
    }

    public static void Set(string name, string? language, string? kind)
    {
        if (string.IsNullOrWhiteSpace(name)) return;
        lock (Gate)
        {
            var all = Load();
            var key = name.Trim();

            var hasLanguage = !string.IsNullOrWhiteSpace(language);
            var hasKind = !string.IsNullOrWhiteSpace(kind);
            if (!hasLanguage && !hasKind)
            {
                if (all.Remove(key)) Write(all);
                return;
            }

            all[key] = new ArtistTag
            {
                Language = hasLanguage ? language!.Trim().ToLowerInvariant() : null,
                Kind = hasKind ? kind!.Trim().ToLowerInvariant() : null,
            };
            Write(all);
        }
    }

    private static void Write(Dictionary<string, ArtistTag> all)
    {
        try { File.WriteAllText(FilePath, JsonSerializer.Serialize(all, Opts)); }
        catch { /* 写失败忽略 */ }
    }
}
