using System;

namespace SubsonicPlayer.Models;

/// <summary>歌手语种（本地按名字字形推断；可在 UI 手动纠正）。</summary>
public enum ArtistLanguage
{
    Other = 0,
    Chinese,
    Western,
    Japanese,
    Korean,
}

/// <summary>歌手类型（组合可本地按名字关键词判断；性别无法可靠推断，默认未知、可手动标注）。</summary>
public enum ArtistKind
{
    Unknown = 0,
    Male,
    Female,
    Group,
}

/// <summary>
/// 纯本地歌手分类器：<b>不访问网络</b>。
/// 语种按文字脚本判断（假名→日本、韩文→韩国、汉字→华语、拉丁→欧美），
/// 类型只可靠地识别「组合」（名字里有多人分隔符/乐队关键词），性别留空由用户标注。
/// </summary>
public static class ArtistClassifier
{
    public static ArtistLanguage DetectLanguage(string? name)
    {
        var s = name ?? "";
        if (ContainsKana(s)) return ArtistLanguage.Japanese;
        if (ContainsHangul(s)) return ArtistLanguage.Korean;
        if (ContainsHan(s)) return ArtistLanguage.Chinese;
        if (ContainsLatin(s)) return ArtistLanguage.Western;
        return ArtistLanguage.Other;
    }

    public static ArtistKind DetectKind(string? name)
    {
        var s = (name ?? "").Trim();
        if (s.Length == 0) return ArtistKind.Unknown;

        string[] groupWords =
        {
            "乐队", "乐团", "合唱", "合唱团", "组合", "男团", "女团", "二人组", "三重奏", "四重奏",
            "band", "orchestra", "choir", "ensemble", "trio", "quartet", "quintet", "duo",
            "group", "collective", "crew", "project",
        };
        foreach (var w in groupWords)
        {
            if (s.IndexOf(w, StringComparison.OrdinalIgnoreCase) >= 0)
                return ArtistKind.Group;
        }

        // 多个名字用分隔符连在一起（"A & B" / "A、B" / "AC/DC" / "A + B"…）
        if (s.IndexOf('&') >= 0 || s.IndexOf('、') >= 0 || s.IndexOf('，') >= 0 ||
            s.IndexOf(',') >= 0 || s.IndexOf('/') >= 0 || s.IndexOf('\\') >= 0 ||
            s.IndexOf('+') >= 0)
            return ArtistKind.Group;

        if (s.IndexOf(" and ", StringComparison.OrdinalIgnoreCase) >= 0 ||
            s.IndexOf(" feat", StringComparison.OrdinalIgnoreCase) >= 0 ||
            s.IndexOf(" featuring ", StringComparison.OrdinalIgnoreCase) >= 0 ||
            s.IndexOf(" with ", StringComparison.OrdinalIgnoreCase) >= 0 ||
            s.IndexOf(" x ", StringComparison.OrdinalIgnoreCase) >= 0)
            return ArtistKind.Group;

        return ArtistKind.Unknown;
    }

    public static string ToKey(ArtistLanguage l) => l switch
    {
        ArtistLanguage.Chinese => "chinese",
        ArtistLanguage.Western => "western",
        ArtistLanguage.Japanese => "japanese",
        ArtistLanguage.Korean => "korean",
        _ => "other",
    };

    public static string ToKey(ArtistKind k) => k switch
    {
        ArtistKind.Male => "male",
        ArtistKind.Female => "female",
        ArtistKind.Group => "group",
        _ => "unknown",
    };

    public static string Label(ArtistLanguage l) => l switch
    {
        ArtistLanguage.Chinese => "华语",
        ArtistLanguage.Western => "欧美",
        ArtistLanguage.Japanese => "日本",
        ArtistLanguage.Korean => "韩国",
        _ => "其他",
    };

    public static string Label(ArtistKind k) => k switch
    {
        ArtistKind.Male => "男",
        ArtistKind.Female => "女",
        ArtistKind.Group => "组合",
        _ => "未知",
    };

    public static bool TryParseLanguage(string? s, out ArtistLanguage language)
    {
        language = ArtistLanguage.Other;
        if (string.IsNullOrWhiteSpace(s)) return false;
        switch (s.Trim().ToLowerInvariant())
        {
            case "chinese": language = ArtistLanguage.Chinese; return true;
            case "western": language = ArtistLanguage.Western; return true;
            case "japanese": language = ArtistLanguage.Japanese; return true;
            case "korean": language = ArtistLanguage.Korean; return true;
            case "other": language = ArtistLanguage.Other; return true;
            default: return false;
        }
    }

    public static bool TryParseKind(string? s, out ArtistKind kind)
    {
        kind = ArtistKind.Unknown;
        if (string.IsNullOrWhiteSpace(s)) return false;
        switch (s.Trim().ToLowerInvariant())
        {
            case "male": kind = ArtistKind.Male; return true;
            case "female": kind = ArtistKind.Female; return true;
            case "group": kind = ArtistKind.Group; return true;
            case "unknown": kind = ArtistKind.Unknown; return true;
            default: return false;
        }
    }

    private static bool ContainsKana(string s)
    {
        foreach (var c in s)
            if (c >= '\u3040' && c <= '\u30FF') return true;
        return false;
    }

    private static bool ContainsHangul(string s)
    {
        foreach (var c in s)
            if ((c >= '\u1100' && c <= '\u11FF') || (c >= '\uAC00' && c <= '\uD7AF')) return true;
        return false;
    }

    private static bool ContainsHan(string s)
    {
        foreach (var c in s)
            if ((c >= '\u4E00' && c <= '\u9FFF') || (c >= '\u3400' && c <= '\u4DBF')) return true;
        return false;
    }

    private static bool ContainsLatin(string s)
    {
        foreach (var c in s)
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) return true;
        return false;
    }
}
