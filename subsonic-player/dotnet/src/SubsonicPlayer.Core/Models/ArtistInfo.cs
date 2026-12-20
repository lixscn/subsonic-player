using System.Collections.Generic;

namespace SubsonicPlayer.Models;

/// <summary>
/// 艺术家简介信息（OpenSubsonic getArtistInfo2）。
/// 服务端不支持时 <see cref="Biography"/> / <see cref="ImageUrl"/> 为空、<see cref="SimilarArtists"/> 为空列表。
/// </summary>
public class ArtistInfo
{
    public string Biography { get; set; } = "";
    public string ImageUrl { get; set; } = "";
    public List<Artist> SimilarArtists { get; set; } = new();
}
