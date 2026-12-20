namespace SubsonicPlayer.Models;

public class Song
{
    public string Id { get; set; } = "";
    public string Title { get; set; } = "";
    public string Artist { get; set; } = "";
    public string ArtistId { get; set; } = "";
    public string Album { get; set; } = "";
    public string AlbumId { get; set; } = "";
    public int Duration { get; set; }
    public int Track { get; set; }
    public int Year { get; set; }
    public string CoverArtId { get; set; } = "";
    public string Suffix { get; set; } = "";
    public int BitRate { get; set; }
    public string ContentType { get; set; } = "";
    public string Genre { get; set; } = "";

    /// <summary>用户评分（0 = 未评分，1–5 星；OpenSubsonic setRating / 响应里的 rating）。</summary>
    public int Rating { get; set; }

    /// <summary>直连流地址（互联网电台等非服务端曲目；非空时直接用它建流，忽略服务端 stream 端点）。</summary>
    [System.Text.Json.Serialization.JsonIgnore]
    public string DirectUrl { get; set; } = "";

    /// <summary>ReplayGain 曲目增益（dB；double.NaN 表示服务端未提供）。</summary>
    public double ReplayGainTrackGain { get; set; } = double.NaN;

    /// <summary>ReplayGain 专辑增益（dB；double.NaN 表示未提供）。</summary>
    public double ReplayGainAlbumGain { get; set; } = double.NaN;

    /// <summary>ReplayGain 曲目峰值（线性，&gt;=1 可能削波；double.NaN 表示未提供）。</summary>
    public double ReplayGainTrackPeak { get; set; } = double.NaN;
}
