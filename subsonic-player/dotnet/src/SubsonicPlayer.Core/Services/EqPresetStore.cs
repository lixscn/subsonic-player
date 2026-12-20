using System.Collections.Generic;
using System.IO;
using System.Text.Json;

namespace SubsonicPlayer.Services;

/// <summary>
/// 自定义 EQ 预设（10 段增益）持久化：数据目录下 <c>eq-presets.json</c>。
/// 绿色版随包走（数据目录在 exe 旁 data\）。
/// </summary>
public static class EqPresetStore
{
    private static readonly object Gate = new();
    private static readonly JsonSerializerOptions Opts = new() { WriteIndented = true };

    private static string FilePath => Path.Combine(AppPaths.DataDirectory, "eq-presets.json");

    public static Dictionary<string, float[]> Load()
    {
        lock (Gate)
        {
            try
            {
                if (File.Exists(FilePath))
                {
                    var json = File.ReadAllText(FilePath);
                    return JsonSerializer.Deserialize<Dictionary<string, float[]>>(json)
                           ?? new Dictionary<string, float[]>();
                }
            }
            catch { /* 损坏则回退空 */ }
            return new Dictionary<string, float[]>();
        }
    }

    public static void Save(string name, float[] gains)
    {
        if (string.IsNullOrWhiteSpace(name)) return;
        lock (Gate)
        {
            var all = Load();
            all[name.Trim()] = gains;
            Write(all);
        }
    }

    public static void Delete(string name)
    {
        if (string.IsNullOrEmpty(name)) return;
        lock (Gate)
        {
            var all = Load();
            if (all.Remove(name)) Write(all);
        }
    }

    private static void Write(Dictionary<string, float[]> all)
    {
        try { File.WriteAllText(FilePath, JsonSerializer.Serialize(all, Opts)); }
        catch { /* 写失败忽略 */ }
    }
}
