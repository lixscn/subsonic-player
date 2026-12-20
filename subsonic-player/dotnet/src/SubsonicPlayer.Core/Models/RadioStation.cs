namespace SubsonicPlayer.Models;

/// <summary>互联网电台（OpenSubsonic getInternetRadioStations）。</summary>
public class RadioStation
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string StreamUrl { get; set; } = "";
    public string HomePageUrl { get; set; } = "";
}
