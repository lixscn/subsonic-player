/** 原生鸿蒙客户端的领域模型与 Subsonic JSON DTO。 */

export interface ServerConfig {
  lanUrl: string;
  wanUrl: string;
  username: string;
  password: string;
}

export class Song {
  id: string = '';
  title: string = '';
  artist: string = '';
  artistId: string = '';
  album: string = '';
  albumId: string = '';
  durationSec: number = 0;
  suffix: string = '';
  coverArt: string = '';
  bitRate: number = 0;
  /** 互联网电台的直播流地址；普通歌曲为空，播放时由 ApiClient 拼服务端 stream 地址。 */
  streamUrl: string = '';
  homepageUrl: string = '';

  constructor(id: string, title: string) {
    this.id = id;
    this.title = title;
  }
}

export class Album {
  id: string = '';
  name: string = '';
  artist: string = '';
  artistId: string = '';
  coverArt: string = '';
  songCount: number = 0;
  year: number = 0;
  score: number = 0;
}

export class LyricLine {
  timeSec: number = -1;
  text: string = '';

  constructor(timeSec: number, text: string) {
    this.timeSec = timeSec;
    this.text = text;
  }
}

export class Lyrics {
  lines: LyricLine[] = [];
  synced: boolean = false;
  source: string = '';
}

// ---------------- Subsonic JSON DTO ----------------

export interface SubsonicErrorDto {
  code?: number;
  message?: string;
}

export interface SongDto {
  id?: string;
  title?: string;
  artist?: string;
  artistId?: string;
  album?: string;
  albumId?: string;
  duration?: number;
  suffix?: string;
  coverArt?: string;
  bitRate?: number;
  contentType?: string;
  streamUrl?: string;
  homepageUrl?: string;
}

export interface AlbumDto {
  id?: string;
  name?: string;
  artist?: string;
  artistId?: string;
  coverArt?: string;
  songCount?: number;
  year?: number;
}

export interface AlbumListDto {
  album?: AlbumDto[];
}

export interface AlbumDetailDto {
  id?: string;
  name?: string;
  artist?: string;
  artistId?: string;
  coverArt?: string;
  songCount?: number;
  year?: number;
  song?: SongDto[];
  entry?: SongDto[];
}

export interface RandomSongsDto {
  song?: SongDto[];
}

export interface SearchResult3Dto {
  song?: SongDto[];
}

export interface RadioStationDto {
  id?: string;
  name?: string;
  title?: string;
  streamUrl?: string;
  homepageUrl?: string;
}

export interface InternetRadioDto {
  internetRadioStation?: RadioStationDto[];
}

export interface StructuredLyricLineDto {
  start?: number;
  value?: string;
}

export interface StructuredLyricsDto {
  displayArtist?: string;
  displayTitle?: string;
  synced?: boolean;
  line?: StructuredLyricLineDto[];
}

export interface LyricsListDto {
  structuredLyrics?: StructuredLyricsDto[];
}

export interface LegacyLyricsDto {
  value?: string;
  artist?: string;
  title?: string;
}

export interface SubsonicBodyDto {
  status?: string;
  version?: string;
  type?: string;
  serverVersion?: string;
  error?: SubsonicErrorDto;
  albumList2?: AlbumListDto;
  album?: AlbumDetailDto;
  randomSongs?: RandomSongsDto;
  searchResult3?: SearchResult3Dto;
  internetRadioStations?: InternetRadioDto;
  lyricsList?: LyricsListDto;
  lyrics?: LegacyLyricsDto;
}

export interface SubsonicEnvelopeDto {
  /** 解析前会把 JSON 里的 "subsonic-response" 键规范成该合法 ArkTS 标识符。 */
  subsonicResponse?: SubsonicBodyDto;
}
