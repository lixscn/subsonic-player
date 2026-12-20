namespace SubsonicPlayer.Models;

/// <summary>其他客户端正在播放的曲目（OpenSubsonic getNowPlaying）。</summary>
public class NowPlaying
{
    public Song Song { get; set; } = new();
    public string Username { get; set; } = "";
    public int MinutesAgo { get; set; }
    public string PlayerName { get; set; } = "";
    public string PlayerId { get; set; } = "";
}
