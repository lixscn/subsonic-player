import { http } from '@kit.NetworkKit';
import {
  Album,
  AlbumDetailDto,
  AlbumDto,
  LyricLine,
  Lyrics,
  ServerConfig,
  Song,
  SongDto,
  StructuredLyricsDto,
  SubsonicBodyDto,
  SubsonicEnvelopeDto
} from '../model/Models';

/**
 * Subsonic / OpenSubsonic REST 客户端（ArkTS 原生，NetworkKit）。
 *
 * 认证使用标准 u/p 参数；f=json。地址按「内网优先、失败回退外网」选择，
 * 只在 ping 成功后才提交 baseUrl。密码只存在应用沙箱 Preferences / 请求参数里。
 */
export class ApiClient {
  private lanUrl: string = '';
  private wanUrl: string = '';
  private username: string = '';
  private password: string = '';
  private baseUrl: string = '';
  private apiVersion: string = '1.16.1';
  private clientName: string = 'SubsonicPlayer-HOS';

  configure(config: ServerConfig): void {
    this.lanUrl = ApiClient.cleanBase(config.lanUrl);
    this.wanUrl = ApiClient.cleanBase(config.wanUrl);
    this.username = config.username;
    this.password = config.password;
    // 先把内网作为候选；connect() 探测成功后才保留/切换到可用地址。
    this.baseUrl = this.lanUrl.length > 0 ? this.lanUrl : this.wanUrl;
  }

  getBaseUrl(): string {
    return this.baseUrl;
  }

  private static cleanBase(value: string): string {
    return value.trim().replace(/\/+$/, '');
  }

  private authQuery(extra: string): string {
    let qs: string = 'u=' + encodeURIComponent(this.username)
      + '&p=' + encodeURIComponent(this.password)
      + '&v=' + this.apiVersion
      + '&c=' + this.clientName
      + '&f=json';
    return qs + extra;
  }

  private urlOn(base: string, endpoint: string, extra: string): string {
    return base + '/rest/' + endpoint + '?' + this.authQuery(extra);
  }

  /** 给 AVPlayer 用的原始音频 URL（不带 f=json）。 */
  streamUrl(songId: string): string {
    if (this.baseUrl.length === 0) {
      return '';
    }
    // music-tag-web 的 /rest/stream 会 301 到 /rest/stream/；AVPlayer 媒体通道不跟随该重定向，直接使用规范尾斜杠地址。
    // format=raw 请求服务器原始音频字节，避免无意义的转码和兼容性变化。
    return this.urlOn(this.baseUrl, 'stream/', '&id=' + encodeURIComponent(songId) + '&format=raw');
  }

  coverUrl(coverArtId: string, size: number): string {
    if (this.baseUrl.length === 0 || coverArtId.length === 0) {
      return '';
    }
    // 图片通道同样不依赖 301 重定向。
    return this.urlOn(this.baseUrl, 'getCoverArt/',
      '&id=' + encodeURIComponent(coverArtId) + '&size=' + size);
  }

  private async requestOn(base: string, endpoint: string, extra: string,
    connectTimeout: number, readTimeout: number): Promise<SubsonicBodyDto> {
    let url: string = this.urlOn(base, endpoint, extra);
    let request: http.HttpRequest = http.createHttp();
    try {
      let headers: Record<string, string> = { 'Accept': 'application/json' };
      let response: http.HttpResponse = await request.request(url, {
        method: http.RequestMethod.GET,
        header: headers,
        expectDataType: http.HttpDataType.STRING,
        connectTimeout: connectTimeout,
        readTimeout: readTimeout
      });
      if (response.responseCode !== 200) {
        throw new Error('服务器返回 HTTP ' + response.responseCode);
      }
      let text: string = response.result as string;
      if (text.length === 0) {
        throw new Error('服务器返回空响应');
      }
      // ArkTS 禁止用中括号读取接口属性；只把协议顶层带连字符的键名规范化后再解析。
      let normalized: string = text.replace('"subsonic-response"', '"subsonicResponse"');
      let envelope: SubsonicEnvelopeDto = JSON.parse(normalized) as SubsonicEnvelopeDto;
      let body: SubsonicBodyDto | undefined = envelope.subsonicResponse;
      if (body === undefined) {
        throw new Error('响应缺少 subsonic-response 节点');
      }
      if (body.status !== 'ok') {
        let message: string = body.error?.message ?? '服务端拒绝请求';
        let code: number = body.error?.code ?? -1;
        throw new Error(code + ' · ' + message);
      }
      return body;
    } finally {
      request.destroy();
    }
  }

  private async request(endpoint: string, extra: string = ''): Promise<SubsonicBodyDto> {
    if (this.baseUrl.length === 0) {
      throw new Error('尚未配置音乐服务器');
    }
    return await this.requestOn(this.baseUrl, endpoint, extra, 6000, 20000);
  }

  /** 探测指定地址；不改变当前 baseUrl。 */
  async pingOn(base: string, timeoutMs: number): Promise<boolean> {
    if (base.length === 0) {
      return false;
    }
    try {
      let body: SubsonicBodyDto = await this.requestOn(base, 'ping', '', timeoutMs, timeoutMs);
      return body.status === 'ok';
    } catch (err) {
      return false;
    }
  }

  /** 内网优先，失败回退外网；只有探测成功才提交 baseUrl。 */
  async connect(): Promise<boolean> {
    if (this.lanUrl.length > 0 && await this.pingOn(this.lanUrl, 4500)) {
      this.baseUrl = this.lanUrl;
      return true;
    }
    if (this.wanUrl.length > 0 && this.wanUrl !== this.lanUrl && await this.pingOn(this.wanUrl, 8000)) {
      this.baseUrl = this.wanUrl;
      return true;
    }
    return false;
  }

  private toSong(dto: SongDto): Song {
    let song: Song = new Song(dto.id ?? '', dto.title ?? '(未知曲目)');
    song.artist = dto.artist ?? '未知艺术家';
    song.artistId = dto.artistId ?? '';
    song.album = dto.album ?? '';
    song.albumId = dto.albumId ?? '';
    song.durationSec = dto.duration ?? 0;
    song.suffix = dto.suffix ?? '';
    song.coverArt = dto.coverArt ?? '';
    song.bitRate = dto.bitRate ?? 0;
    song.streamUrl = dto.streamUrl ?? '';
    song.homepageUrl = dto.homepageUrl ?? '';
    return song;
  }

  private toAlbum(dto: AlbumDto): Album {
    let album: Album = new Album();
    album.id = dto.id ?? '';
    album.name = dto.name ?? '(未知专辑)';
    album.artist = dto.artist ?? '';
    album.artistId = dto.artistId ?? '';
    album.coverArt = dto.coverArt ?? '';
    album.songCount = dto.songCount ?? 0;
    album.year = dto.year ?? 0;
    return album;
  }

  async getAlbumList(type: string, size: number = 20, offset: number = 0): Promise<Album[]> {
    let extra: string = '&type=' + encodeURIComponent(type) + '&size=' + size + '&offset=' + offset;
    let body: SubsonicBodyDto = await this.request('getAlbumList2', extra);
    let list: AlbumDto[] = body.albumList2?.album ?? [];
    let out: Album[] = [];
    for (let i = 0; i < list.length; i++) {
      out.push(this.toAlbum(list[i]));
    }
    return out;
  }

  /** 标准接口；老服务端若不支持/为空，回退到随机专辑各取首曲（与 Android 端策略一致）。 */
  async getRandomSongs(size: number = 20): Promise<Song[]> {
    let out: Song[] = [];
    try {
      let body: SubsonicBodyDto = await this.request('getRandomSongs', '&size=' + size);
      let list: SongDto[] = body.randomSongs?.song ?? [];
      for (let i = 0; i < list.length; i++) {
        out.push(this.toSong(list[i]));
      }
      if (out.length > 0) {
        return out;
      }
    } catch (err) {
      // 继续走兼容兜底
    }
    let albums: Album[] = await this.getAlbumList('random', Math.min(size, 12), 0);
    for (let i = 0; i < albums.length && out.length < size; i++) {
      try {
        let songs: Song[] = await this.getAlbumSongs(albums[i].id);
        if (songs.length > 0) {
          out.push(songs[0]);
        }
      } catch (err) {
        // 单张失败不影响其余专辑
      }
    }
    return out;
  }

  async getAlbumSongs(albumId: string): Promise<Song[]> {
    let body: SubsonicBodyDto = await this.request('getAlbum', '&id=' + encodeURIComponent(albumId));
    let detail: AlbumDetailDto | undefined = body.album;
    if (detail === undefined) {
      return [];
    }
    let raw: SongDto[] = detail.song ?? detail.entry ?? [];
    let out: Song[] = [];
    for (let i = 0; i < raw.length; i++) {
      out.push(this.toSong(raw[i]));
    }
    return out;
  }

  async searchSongs(query: string, count: number = 30): Promise<Song[]> {
    let extra: string = '&query=' + encodeURIComponent(query)
      + '&songCount=' + count + '&albumCount=0&artistCount=0&playlistCount=0';
    let body: SubsonicBodyDto = await this.request('search3', extra);
    let raw: SongDto[] = body.searchResult3?.song ?? [];
    let out: Song[] = [];
    for (let i = 0; i < raw.length; i++) {
      out.push(this.toSong(raw[i]));
    }
    return out;
  }

  async getRadioStations(): Promise<Song[]> {
    let body: SubsonicBodyDto = await this.request('getInternetRadioStations');
    let raw = body.internetRadioStations?.internetRadioStation ?? [];
    let out: Song[] = [];
    for (let i = 0; i < raw.length; i++) {
      let dto = raw[i];
      let station: Song = new Song(dto.id ?? ('radio-' + i), dto.name ?? dto.title ?? '互联网电台');
      station.streamUrl = dto.streamUrl ?? '';
      station.homepageUrl = dto.homepageUrl ?? '';
      station.suffix = 'radio';
      out.push(station);
    }
    return out;
  }

  private parseLegacyLyrics(text: string): Lyrics {
    let result: Lyrics = new Lyrics();
    let rows: string[] = text.split(/\r?\n/);
    let tagged: LyricLine[] = [];
    let plain: LyricLine[] = [];
    let tagRegex: RegExp = /\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]/g;
    for (let i = 0; i < rows.length; i++) {
      let row: string = rows[i].trim();
      if (row.length === 0) {
        continue;
      }
      let content: string = row.replace(tagRegex, '').trim();
      let matched: boolean = false;
      tagRegex.lastIndex = 0;
      let m: RegExpExecArray | null = tagRegex.exec(row);
      while (m !== null) {
        matched = true;
        let minutes: number = parseInt(m[1], 10);
        let seconds: number = parseInt(m[2], 10);
        let frac: string = m[3] ?? '';
        let millis: number = 0;
        if (frac.length > 0) {
          while (frac.length < 3) {
            frac += '0';
          }
          millis = parseInt(frac.substring(0, 3), 10);
        }
        if (content.length > 0) {
          tagged.push(new LyricLine(minutes * 60 + seconds + millis / 1000, content));
        }
        m = tagRegex.exec(row);
      }
      if (!matched && content.length > 0) {
        plain.push(new LyricLine(-1, content));
      }
    }
    if (tagged.length > 0) {
      tagged.sort((a: LyricLine, b: LyricLine): number => a.timeSec - b.timeSec);
      result.lines = tagged;
      result.synced = true;
      result.source = 'LRC';
    } else {
      result.lines = plain;
      result.synced = false;
      result.source = '纯文本';
    }
    return result;
  }

  /**
   * 歌词三级来源中的服务端两级：OpenSubsonic getLyricsBySongId（结构化同步词）
   * → 旧 getLyrics（LRC/纯文本）。联网兜底留给后续版本，原生版不引三方依赖。
   */
  async loadLyrics(song: Song): Promise<Lyrics> {
    let result: Lyrics = new Lyrics();
    try {
      let body: SubsonicBodyDto = await this.request('getLyricsBySongId',
        '&id=' + encodeURIComponent(song.id));
      let lists: StructuredLyricsDto[] = body.lyricsList?.structuredLyrics ?? [];
      if (lists.length > 0) {
        let lines: LyricLine[] = [];
        let raw = lists[0].line ?? [];
        for (let i = 0; i < raw.length; i++) {
          let text: string = (raw[i].value ?? '').trim();
          if (text.length > 0) {
            lines.push(new LyricLine((raw[i].start ?? 0) / 1000, text));
          }
        }
        if (lines.length > 0) {
          lines.sort((a: LyricLine, b: LyricLine): number => a.timeSec - b.timeSec);
          result.lines = lines;
          result.synced = lists[0].synced !== false;
          result.source = 'OpenSubsonic';
          return result;
        }
      }
    } catch (err) {
      // 旧接口兜底
    }
    try {
      let body: SubsonicBodyDto = await this.request('getLyrics',
        '&artist=' + encodeURIComponent(song.artist) + '&title=' + encodeURIComponent(song.title));
      let text: string = body.lyrics?.value ?? '';
      if (text.trim().length > 0) {
        return this.parseLegacyLyrics(text);
      }
    } catch (err) {
      // 无歌词
    }
    return result;
  }
}

export function formatTime(ms: number): string {
  if (ms <= 0 || !Number.isFinite(ms)) {
    return '0:00';
  }
  let total: number = Math.floor(ms / 1000);
  let minutes: number = Math.floor(total / 60);
  let seconds: number = total % 60;
  return minutes.toString() + ':' + (seconds < 10 ? '0' : '') + seconds.toString();
}
