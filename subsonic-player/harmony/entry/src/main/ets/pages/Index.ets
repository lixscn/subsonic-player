import { common } from '@kit.AbilityKit';
import { ApiClient, formatTime } from '../core/ApiClient';
import { ConfigStore } from '../core/ConfigStore';
import { DlnaController, DlnaDevice } from '../core/DlnaController';
import { playerController } from '../core/PlayerController';
import { SideUpdate, SideUpdateResult } from '../core/SideUpdate';
import BuildProfile from 'BuildProfile';
import { Album, LyricLine, Lyrics, ServerConfig, Song } from '../model/Models';

// 统一视觉配色；产品名、原有接入与功能保持不变。
const COLOR_BG: string = '#0B0E15';
const COLOR_SURFACE: string = '#10141E';
const COLOR_SURFACE_ALT: string = '#151A26';
const COLOR_TEXT: string = '#EEF2F9';
const COLOR_DIM: string = '#8D99AF';
const COLOR_ACCENT: string = '#37E6B0';
const COLOR_ERROR: string = '#FF6B81';
const PRIVACY_URL: string = 'https://www.lixs.fun/privacy-harmony.html';
const REPORT_EMAIL: string = '67689480@qq.com';

/**
 * Subsonic Player 原生鸿蒙界面（ArkUI Stage）。
 * 所有页面都是原生 ArkUI 组件；音频为 AVPlayer，播控为 AVSession，无 WebView / 兼容层。
 */
@Entry
@Component
struct Index {
  private api: ApiClient = new ApiClient();
  private lyricScroller: Scroller = new Scroller();
  private ctx: common.UIAbilityContext | null = null;
  private lyricToken: number = 0;
  private dlna: DlnaController = new DlnaController();

  @State tab: number = 0;
  @State loadedConfig: boolean = false;
  @State connected: boolean = false;
  @State statusText: string = '未连接';
  @State homeError: string = '';
  @State homeLoading: boolean = false;

  // 设置表单
  @State editLan: string = '';
  @State editWan: string = '';
  @State editUser: string = '';
  @State editPass: string = '';
  @State saveBusy: boolean = false;
  @State privacyDialog: boolean = false;
  @State castPicker: boolean = false;
  @State castScanning: boolean = false;
  @State castDevices: DlnaDevice[] = [];
  @State castError: string = '';
  @State castDeviceName: string = '';

  // 发现 / 曲库 / 搜索 / 电台
  @State albums: Album[] = [];
  @State discoverSongs: Song[] = [];
  @State currentAlbumId: string = '';
  @State currentAlbumName: string = '';
  @State albumSongs: Song[] = [];
  @State albumLoading: boolean = false;
  @State searchText: string = '';
  @State searchSongs: Song[] = [];
  @State searching: boolean = false;
  @State radioStations: Song[] = [];
  @State radioLoading: boolean = false;

  // 播放器
  @State hasSong: boolean = false;
  @State showPlayer: boolean = false;
  @State currentSong: Song | null = null;
  @State isPlaying: boolean = false;
  @State positionMs: number = 0;
  @State durationMs: number = 0;
  @State queueIndex: number = 0;
  @State queueLength: number = 0;
  @State playerError: string = '';
  @State lyrics: Lyrics = new Lyrics();
  @State lyricsLoading: boolean = false;
  @State lyricsNote: string = '';
  @State activeLyric: number = -1;

  aboutToAppear(): void {
    this.initController().catch((err: Error) => {
      this.homeError = '初始化失败：' + err.message;
    });
  }

  private async initController(): Promise<void> {
    this.ctx = getContext(this) as common.UIAbilityContext;
    playerController.setApi(this.api);
    if (this.ctx !== null) {
      playerController.setContext(this.ctx);
    }
    playerController.onTrackChanged = (song: Song): void => {
      this.currentSong = song;
      this.hasSong = true;
      this.queueLength = playerController.queue.length;
      this.queueIndex = playerController.index;
      this.playerError = '';
      this.loadLyricsFor(song);
    };
    playerController.onPlayStateChanged = (playing: boolean): void => {
      this.isPlaying = playing;
    };
    playerController.onProgress = (posMs: number, durationMs: number): void => {
      this.positionMs = posMs;
      this.durationMs = durationMs;
      this.updateActiveLyric(posMs);
    };
    playerController.onError = (message: string): void => {
      this.playerError = message;
    };
    if (this.ctx === null) {
      return;
    }
    // 首启先取得用户对隐私政策的明确同意；未同意前不读取账号、不发起网络请求。
    const accepted: boolean = await ConfigStore.hasPrivacyConsent(this.ctx);
    if (!accepted) {
      this.tab = 3;
      this.privacyDialog = true;
      return;
    }
    await this.restoreSavedServer();
  }

  private async restoreSavedServer(): Promise<void> {
    if (this.ctx === null) {
      return;
    }
    let saved: ServerConfig | null = await ConfigStore.load(this.ctx);
    if (saved !== null) {
      this.applyConfigToForm(saved);
      this.loadedConfig = true;
      // 等待首帧完成后再发起网络请求，避免冷启动时 NetworkKit 尚未就绪的首次探测被丢弃。
      await new Promise<void>((resolve) => {
        setTimeout(() => {
          resolve();
        }, 500);
      });
      await this.connectAndLoad();
      // 首次探测失败时重建 ApiClient 并重新读取持久化配置；不复用可能处于异常状态的原生 HTTP 实例。
      for (let attempt: number = 0; attempt < 4 && !this.connected; attempt++) {
        await new Promise<void>((resolve) => {
          setTimeout(() => {
            resolve();
          }, 1500);
        });
        const freshApi: ApiClient = new ApiClient();
        this.api = freshApi;
        playerController.setApi(freshApi);
        const freshConfig: ServerConfig | null = await ConfigStore.load(this.ctx);
        if (freshConfig !== null) {
          this.applyConfigToForm(freshConfig);
        }
        await this.connectAndLoad();
      }
    } else {
      this.tab = 3;
    }
  }

  private async agreePrivacyPolicy(): Promise<void> {
    if (this.ctx === null) {
      return;
    }
    const saved: boolean = await ConfigStore.acceptPrivacy(this.ctx);
    if (!saved) {
      this.homeError = '无法保存隐私选择，请重试';
      return;
    }
    this.privacyDialog = false;
    await this.restoreSavedServer();
    if (this.connected) {
      this.tab = 0;
    }
  }

  private declinePrivacyPolicy(): void {
    this.privacyDialog = false;
    if (this.ctx !== null) {
      this.ctx.terminateSelf().catch((err: Error) => {
        console.error('terminateSelf failed: ' + err.message);
      });
    }
  }

  private openPrivacyPolicy(): void {
    if (this.ctx !== null) {
      this.ctx.openLink(PRIVACY_URL).catch((err: Error) => {
        console.error('open privacy policy failed: ' + err.message);
      });
    }
  }

  private async scanDlna(): Promise<void> {
    this.castScanning = true;
    this.castError = '';
    this.castDevices = [];
    try {
      this.castDevices = await this.dlna.discover();
      if (this.castDevices.length === 0) {
        this.castError = '未发现可投放的 DLNA 设备。请确认音箱、电视或功放与手机连接在同一局域网，并支持 DLNA/UPnP 投放。';
      }
    } catch (err) {
      let message: string = err instanceof Error ? err.message : String(err);
      this.castError = '搜索失败：' + message;
    } finally {
      this.castScanning = false;
    }
  }

  private openDlnaPicker(): void {
    this.castPicker = true;
    this.scanDlna().catch((err: Error) => {
      this.castError = err.message;
      this.castScanning = false;
    });
  }

  private async castCurrentTo(device: DlnaDevice): Promise<void> {
    if (this.currentSong === null) {
      this.castError = '请先选择并播放一首歌曲，再选择投放设备';
      return;
    }
    this.castError = '正在连接 ' + device.name + '…';
    try {
      const url: string = this.currentSong.streamUrl.length > 0
        ? this.currentSong.streamUrl : this.api.streamUrl(this.currentSong.id);
      await playerController.pause();
      await this.dlna.cast(this.currentSong, url, device);
      this.castDeviceName = device.name;
      this.isPlaying = true;
      this.playerError = '';
      this.castError = '';
      this.castPicker = false;
    } catch (err) {
      let message: string = err instanceof Error ? err.message : String(err);
      this.castError = '投放失败：' + message;
      try {
        await playerController.resume();
      } catch (resumeErr) {
      }
    }
  }

  private stopCastingAndResumeLocal(): void {
    this.dlna.stop().then(async () => {
      this.castDeviceName = '';
      this.isPlaying = false;
      try {
        await playerController.resume();
      } catch (err) {
        this.playerError = err instanceof Error ? err.message : String(err);
      }
    }).catch((err: Error) => {
      this.playerError = '停止投放失败：' + err.message;
    });
  }

  private togglePlayback(): void {
    if (this.castDeviceName.length > 0) {
      this.dlna.toggleRemote().then((playing: boolean) => {
        this.isPlaying = playing;
        if (!playing) {
          playerController.pause().catch((err: Error) => {
            this.playerError = err.message;
          });
        }
      }).catch((err: Error) => {
        this.playerError = '控制投放设备失败：' + err.message;
      });
    } else {
      playerController.toggle();
    }
  }

  private applyConfigToForm(config: ServerConfig): void {
    this.editLan = config.lanUrl;
    this.editWan = config.wanUrl;
    this.editUser = config.username;
    this.editPass = config.password;
    // 仅填充表单不会初始化网络客户端；冷启动读取已保存配置后必须同步配置 ApiClient，否则探测地址为空。
    this.api.configure(config);
  }

  private async connectAndLoad(): Promise<void> {
    this.homeLoading = true;
    this.homeError = '';
    this.statusText = '正在连接…';
    try {
      let ok: boolean = await this.api.connect();
      this.connected = ok;
      if (!ok) {
        this.statusText = '未连接';
        this.homeError = '内网/外网地址均无法连接。请检查服务器、地址和账号。';
        return;
      }
      this.statusText = '已连接';
      this.checkSideloadUpdate();
      await this.loadDiscover();
    } catch (err) {
      let message: string = err instanceof Error ? err.message : String(err);
      this.homeError = '加载失败：' + message;
      this.statusText = '连接异常';
    } finally {
      this.homeLoading = false;
    }
  }

  private async loadDiscover(): Promise<void> {
    this.homeError = '';
    try {
      this.albums = await this.api.getAlbumList('newest', 20, 0);
      this.discoverSongs = await this.api.getRandomSongs(8);
    } catch (err) {
      let message: string = err instanceof Error ? err.message : String(err);
      this.homeError = '发现页加载失败：' + message;
    }
  }

  /**
   * 只有官网侧载产品（website）才启用；应用市场产品 default 在编译与运行期均不会进入此逻辑。
   * 公开 HarmonyOS SDK 不向第三方应用开放 installBundle，因此这里完成下载/验签后只能提示用户通过系统安装界面安装 HAP。
   */
  private async checkSideloadUpdate(): Promise<void> {
    if (!BuildProfile.ENABLE_SELF_UPDATE || this.ctx === null) {
      return;
    }
    try {
      let result: SideUpdateResult = await SideUpdate.checkAndDownload('1.3.0', this.ctx.cacheDir + '/updates');
      if (result.available) {
        this.homeError = '新版本 ' + result.versionName + ' 已下载并通过签名校验。请用系统文件管理打开以下安装包并由系统确认安装：' + result.path;
      }
    } catch (err) {
      // 更新服务不可用不影响原有服务播放；静默保留当前版本。
    }
  }

  private async saveAndConnect(): Promise<void> {
    if (this.saveBusy) {
      return;
    }
    let lan: string = this.editLan.trim();
    let wan: string = this.editWan.trim();
    let user: string = this.editUser.trim();
    if (lan.length === 0 && wan.length === 0) {
      this.homeError = '请至少填写内网或外网地址';
      return;
    }
    if (user.length === 0) {
      this.homeError = '请填写用户名';
      return;
    }
    if (!lan.startsWith('http://') && !lan.startsWith('https://') && lan.length > 0) {
      this.homeError = '内网地址需以 http:// 或 https:// 开头';
      return;
    }
    if (!wan.startsWith('http://') && !wan.startsWith('https://') && wan.length > 0) {
      this.homeError = '外网地址需以 http:// 或 https:// 开头';
      return;
    }
    this.saveBusy = true;
    try {
      let config: ServerConfig = {
        lanUrl: lan,
        wanUrl: wan,
        username: user,
        password: this.editPass
      };
      this.api.configure(config);
      if (this.ctx !== null) {
        await ConfigStore.save(this.ctx, config);
      }
      this.loadedConfig = true;
      // 中文：保存成功后清掉旧列表，按新服务器重新加载。
      this.albums = [];
      this.discoverSongs = [];
      this.radioStations = [];
      this.currentAlbumId = '';
      this.albumSongs = [];
      this.searchSongs = [];
      this.connected = false;
      await this.connectAndLoad();
    } finally {
      this.saveBusy = false;
    }
  }

  private async switchTab(index: number): Promise<void> {
    this.tab = index;
    if (!this.connected) {
      return;
    }
    try {
      if (index === 1 && this.albums.length === 0) {
        this.albums = await this.api.getAlbumList('alphabeticalByName', 100, 0);
      } else if (index === 2 && this.radioStations.length === 0) {
        await this.loadRadio();
      }
    } catch (err) {
      let message: string = err instanceof Error ? err.message : String(err);
      this.homeError = message;
    }
  }

  private async openAlbum(album: Album): Promise<void> {
    this.currentAlbumId = album.id;
    this.currentAlbumName = album.name;
    this.albumSongs = [];
    this.albumLoading = true;
    this.tab = 1;
    try {
      this.albumSongs = await this.api.getAlbumSongs(album.id);
      if (this.albumSongs.length === 0) {
        this.homeError = '这张专辑没有可播放的歌曲';
      }
    } catch (err) {
      let message: string = err instanceof Error ? err.message : String(err);
      this.homeError = '专辑加载失败：' + message;
    } finally {
      this.albumLoading = false;
    }
  }

  private closeAlbum(): void {
    this.currentAlbumId = '';
    this.currentAlbumName = '';
    this.albumSongs = [];
  }

  private async doSearch(): Promise<void> {
    let query: string = this.searchText.trim();
    if (query.length === 0) {
      this.searchSongs = [];
      return;
    }
    this.searching = true;
    try {
      let result: Song[] = await this.api.searchSongs(query, 30);
      this.searchSongs = result;
      if (result.length === 0) {
        this.homeError = '没有找到匹配的歌曲';
      }
    } catch (err) {
      let message: string = err instanceof Error ? err.message : String(err);
      this.homeError = '搜索失败：' + message;
    } finally {
      this.searching = false;
    }
  }

  private async loadRadio(): Promise<void> {
    this.radioLoading = true;
    try {
      this.radioStations = await this.api.getRadioStations();
    } catch (err) {
      let message: string = err instanceof Error ? err.message : String(err);
      this.homeError = '电台加载失败：' + message;
    } finally {
      this.radioLoading = false;
    }
  }

  private async randomPlay(): Promise<void> {
    if (this.homeLoading) {
      return;
    }
    this.homeLoading = true;
    this.homeError = '';
    try {
      let list: Song[] = await this.api.getRandomSongs(30);
      if (list.length === 0) {
        this.homeError = '没有可播放的歌曲';
        return;
      }
      this.showPlayer = true;
      await playerController.playList(list, 0);
    } catch (err) {
      let message: string = err instanceof Error ? err.message : String(err);
      this.homeError = '随机播放失败：' + message;
    } finally {
      this.homeLoading = false;
    }
  }

  private playFromList(list: Song[], index: number): void {
    this.currentSong = null;
    this.playerError = '';
    this.lyrics = new Lyrics();
    this.activeLyric = -1;
    this.showPlayer = true;
    playerController.playList(list, index).catch((err: Error) => {
      this.playerError = '播放失败：' + err.message;
    });
  }

  private async loadLyricsFor(song: Song): Promise<void> {
    let token: number = ++this.lyricToken;
    this.lyrics = new Lyrics();
    this.activeLyric = -1;
    this.lyricsNote = '';
    if (song.streamUrl.length > 0) {
      this.lyricsLoading = false;
      this.lyricsNote = '电台直播 · 无歌词';
      return;
    }
    this.lyricsLoading = true;
    try {
      let result: Lyrics = await this.api.loadLyrics(song);
      if (token !== this.lyricToken) {
        return;
      }
      this.lyrics = result;
      if (result.lines.length === 0) {
        this.lyricsNote = '暂无歌词';
      } else if (!result.synced) {
        this.lyricsNote = '纯文本歌词';
      } else {
        this.lyricsNote = result.source;
      }
      this.updateActiveLyric(this.positionMs);
    } catch (err) {
      if (token === this.lyricToken) {
        this.lyricsNote = '歌词加载失败';
      }
    } finally {
      if (token === this.lyricToken) {
        this.lyricsLoading = false;
      }
    }
  }

  private updateActiveLyric(positionMs: number): void {
    if (!this.lyrics.synced || this.lyrics.lines.length === 0) {
      return;
    }
    let idx: number = -1;
    for (let i = 0; i < this.lyrics.lines.length; i++) {
      let line: LyricLine = this.lyrics.lines[i];
      if (line.timeSec >= 0 && line.timeSec * 1000 <= positionMs + 150) {
        idx = i;
      } else {
        break;
      }
    }
    if (idx !== this.activeLyric) {
      this.activeLyric = idx;
      if (idx >= 0) {
        try {
          this.lyricScroller.scrollToIndex(idx, true, ScrollAlign.CENTER);
        } catch (err) {
          // 列表尚未布局时忽略滚动
        }
      }
    }
  }

  private songSubtitle(song: Song): string {
    if (song.streamUrl.length > 0) {
      return song.homepageUrl.length > 0 ? song.homepageUrl : '互联网电台 · 直播流';
    }
    let album: string = song.album.length > 0 ? ' · ' + song.album : '';
    return song.artist + album;
  }

  @Builder
  tabButton(index: number, label: string) {
    Column() {
      Text(label)
        .fontSize(13)
        .fontWeight(this.tab === index ? FontWeight.Bold : FontWeight.Regular)
        .fontColor(this.tab === index ? COLOR_ACCENT : COLOR_DIM)
        .padding({ top: 10, bottom: 12 })
    }
    .layoutWeight(1)
    .justifyContent(FlexAlign.Center)
    .onClick(() => {
      if (!this.showPlayer) {
        this.switchTab(index).catch((err: Error) => {
          this.homeError = err.message;
        });
      }
    })
  }

  @Builder
  pageHeader(title: string) {
    Row() {
      Text(title)
        .fontSize(28)
        .fontWeight(FontWeight.Bold)
        .fontColor(COLOR_TEXT)
      Blank()
      if (this.homeLoading) {
        Text('加载中…')
          .fontSize(13)
          .fontColor(COLOR_DIM)
      } else {
        Text(this.statusText)
          .fontSize(13)
          .fontColor(this.connected ? COLOR_ACCENT : COLOR_ERROR)
      }
    }
    .width('100%')
    .padding({ left: 18, right: 18, top: 14, bottom: 10 })
  }

  @Builder
  songRow(song: Song, list: Song[], index: number) {
    Row() {
      Column() {
        Text(song.title)
          .fontSize(16)
          .fontWeight(FontWeight.Medium)
          .fontColor(COLOR_TEXT)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(this.songSubtitle(song))
          .fontSize(12)
          .fontColor(COLOR_DIM)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .margin({ top: 3 })
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)
      if (song.durationSec > 0) {
        Text(formatTime(song.durationSec * 1000))
          .fontSize(12)
          .fontColor(COLOR_DIM)
          .margin({ left: 10 })
      }
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 11, bottom: 11 })
    .backgroundColor(COLOR_SURFACE)
    .borderRadius(12)
    .onClick(() => {
      this.playFromList(list, index);
    })
  }

  @Builder
  albumRow(album: Album, index: number) {
    Row() {
      Text((index + 1).toString())
        .fontSize(13)
        .fontColor(COLOR_ACCENT)
        .width(28)
      Column() {
        Text(album.name)
          .fontSize(16)
          .fontWeight(FontWeight.Medium)
          .fontColor(COLOR_TEXT)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text((album.artist.length > 0 ? album.artist : '未知艺术家')
          + (album.year > 0 ? ' · ' + album.year.toString() : ''))
          .fontSize(12)
          .fontColor(COLOR_DIM)
          .margin({ top: 3 })
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)
      Text('›')
        .fontSize(24)
        .fontColor(COLOR_DIM)
    }
    .width('100%')
    .padding({ left: 12, right: 12, top: 11, bottom: 11 })
    .backgroundColor(COLOR_SURFACE)
    .borderRadius(12)
    .onClick(() => {
      this.openAlbum(album).catch((err: Error) => {
        this.homeError = err.message;
      });
    })
  }

  @Builder
  errorBanner() {
    if (this.homeError.length > 0) {
      Text(this.homeError)
        .fontSize(13)
        .fontColor(COLOR_ERROR)
        .width('100%')
        .padding({ left: 18, right: 18, top: 4, bottom: 6 })
    }
  }

  @Builder
  discoverTab() {
    Column() {
      this.pageHeader('发现')
      this.errorBanner()
      if (!this.connected) {
        Column() {
          Text('还没有连接音乐服务器')
            .fontSize(19)
            .fontColor(COLOR_TEXT)
            .fontWeight(FontWeight.Medium)
        Text('这是原生 HarmonyOS 客户端，使用 ArkTS / ArkUI / AVPlayer。\n连接你自己的 Subsonic 或 OpenSubsonic 服务器开始播放。')
            .fontSize(14)
            .fontColor(COLOR_DIM)
            .textAlign(TextAlign.Center)
            .lineHeight(22)
            .margin({ top: 12, bottom: 24 })
            .padding({ left: 24, right: 24 })
          Button('去设置服务器')
            .fontSize(16)
            .fontColor('#052E23')
            .backgroundColor(COLOR_ACCENT)
            .borderRadius(24)
            .height(48)
            .padding({ left: 28, right: 28 })
            .onClick(() => {
              this.tab = 3;
            })
        }
        .layoutWeight(1)
        .width('100%')
        .justifyContent(FlexAlign.Center)
      } else {
        Row() {
          Button('随机播放 30 首')
            .fontSize(15)
            .fontColor('#052E23')
            .backgroundColor(COLOR_ACCENT)
            .borderRadius(22)
            .layoutWeight(1)
            .height(44)
            .onClick(() => {
              this.randomPlay().catch((err: Error) => {
                this.homeError = err.message;
              });
            })
          Button('刷新')
            .fontSize(15)
            .fontColor(COLOR_TEXT)
            .backgroundColor(COLOR_SURFACE_ALT)
            .borderRadius(22)
            .height(44)
            .margin({ left: 10 })
            .onClick(() => {
              this.homeLoading = true;
              this.loadDiscover().finally(() => {
                this.homeLoading = false;
              });
            })
        }
        .width('100%')
        .padding({ left: 18, right: 18, top: 4, bottom: 10 })

        if (this.discoverSongs.length === 0 && this.albums.length === 0) {
          Column() {
            Text(this.homeLoading ? '正在读取曲库…' : '曲库为空')
              .fontSize(15)
              .fontColor(COLOR_DIM)
          }
          .layoutWeight(1)
          .justifyContent(FlexAlign.Center)
        } else {
          List({ space: 8 }) {
            if (this.discoverSongs.length > 0) {
              ListItem() {
                Text('精选歌曲')
                  .fontSize(18)
                  .fontWeight(FontWeight.Bold)
                  .fontColor(COLOR_TEXT)
                  .padding({ top: 6, bottom: 2 })
              }
              ForEach(this.discoverSongs, (song: Song, index: number) => {
                ListItem() {
                  this.songRow(song, this.discoverSongs, index)
                }
              }, (song: Song, index: number) => 'd_' + song.id + '_' + index.toString())
            }
            if (this.albums.length > 0) {
              ListItem() {
                Text('最近添加')
                  .fontSize(18)
                  .fontWeight(FontWeight.Bold)
                  .fontColor(COLOR_TEXT)
                  .padding({ top: 14, bottom: 2 })
              }
              ForEach(this.albums, (album: Album, index: number) => {
                ListItem() {
                  this.albumRow(album, index)
                }
              }, (album: Album, index: number) => 'a_' + album.id + '_' + index.toString())
            }
          }
          .layoutWeight(1)
          .width('100%')
          .padding({ left: 16, right: 16, bottom: 10 })
          .scrollBar(BarState.Off)
        }
      }
    }
    .width('100%')
    .layoutWeight(1)
  }

  @Builder
  libraryTab() {
    Column() {
      if (this.currentAlbumId.length > 0) {
        Row() {
          Text('‹ 返回')
            .fontSize(15)
            .fontColor(COLOR_ACCENT)
            .padding({ right: 12, top: 8, bottom: 8 })
            .onClick(() => {
              this.closeAlbum();
            })
          Text(this.currentAlbumName)
            .fontSize(20)
            .fontWeight(FontWeight.Bold)
            .fontColor(COLOR_TEXT)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
        }
        .width('100%')
        .padding({ left: 18, right: 18, top: 10, bottom: 8 })
        this.errorBanner()
        if (this.albumLoading) {
          Text('专辑加载中…')
            .fontSize(15)
            .fontColor(COLOR_DIM)
            .margin({ top: 40 })
        } else {
          List({ space: 8 }) {
            ForEach(this.albumSongs, (song: Song, index: number) => {
              ListItem() {
                this.songRow(song, this.albumSongs, index)
              }
            }, (song: Song, index: number) => 'ab_' + song.id + '_' + index.toString())
          }
          .layoutWeight(1)
          .width('100%')
          .padding({ left: 16, right: 16, bottom: 10 })
          .scrollBar(BarState.Off)
        }
      } else {
        this.pageHeader('曲库')
        Row() {
          TextInput({ placeholder: '搜索歌曲 / 歌手 / 专辑', text: this.searchText })
            .fontColor(COLOR_TEXT)
            .placeholderColor(COLOR_DIM)
            .backgroundColor(COLOR_SURFACE)
            .borderRadius(12)
            .layoutWeight(1)
            .height(42)
            .onChange((value: string) => {
              this.searchText = value;
            })
            .onSubmit(() => {
              this.doSearch().catch((err: Error) => {
                this.homeError = err.message;
              });
            })
          Button(this.searching ? '…' : '搜索')
            .fontSize(14)
            .fontColor('#052E23')
            .backgroundColor(COLOR_ACCENT)
            .borderRadius(12)
            .height(42)
            .margin({ left: 8 })
            .onClick(() => {
              this.doSearch().catch((err: Error) => {
                this.homeError = err.message;
              });
            })
        }
        .width('100%')
        .padding({ left: 16, right: 16, bottom: 8 })
        this.errorBanner()
        if (!this.connected) {
          Text('连接服务器后可浏览曲库')
            .fontSize(15)
            .fontColor(COLOR_DIM)
            .margin({ top: 40 })
        } else {
          List({ space: 8 }) {
            if (this.searchSongs.length > 0) {
              ListItem() {
                Text('搜索结果 · ' + this.searchSongs.length.toString() + ' 首')
                  .fontSize(18)
                  .fontWeight(FontWeight.Bold)
                  .fontColor(COLOR_TEXT)
                  .padding({ top: 6, bottom: 2 })
              }
              ForEach(this.searchSongs, (song: Song, index: number) => {
                ListItem() {
                  this.songRow(song, this.searchSongs, index)
                }
              }, (song: Song, index: number) => 's_' + song.id + '_' + index.toString())
            } else if (this.albums.length > 0) {
              ListItem() {
                Text('专辑 · 按名称排序')
                  .fontSize(18)
                  .fontWeight(FontWeight.Bold)
                  .fontColor(COLOR_TEXT)
                  .padding({ top: 6, bottom: 2 })
              }
              ForEach(this.albums, (album: Album, index: number) => {
                ListItem() {
                  this.albumRow(album, index)
                }
              }, (album: Album, index: number) => 'la_' + album.id + '_' + index.toString())
            } else {
              ListItem() {
                Text('正在加载专辑…')
                  .fontSize(15)
                  .fontColor(COLOR_DIM)
                  .padding({ top: 30 })
              }
            }
          }
          .layoutWeight(1)
          .width('100%')
          .padding({ left: 16, right: 16, bottom: 10 })
          .scrollBar(BarState.Off)
        }
      }
    }
    .width('100%')
    .layoutWeight(1)
  }

  @Builder
  radioTab() {
    Column() {
      this.pageHeader('电台')
      Text('服务端配置的互联网电台，点击即可原生直连播放。')
        .fontSize(13)
        .fontColor(COLOR_DIM)
        .width('100%')
        .padding({ left: 18, right: 18, bottom: 8 })
      this.errorBanner()
      if (!this.connected) {
        Text('连接服务器后显示电台')
          .fontSize(15)
          .fontColor(COLOR_DIM)
          .margin({ top: 40 })
      } else if (this.radioStations.length === 0) {
        Column() {
          Text(this.radioLoading ? '正在读取电台…' : '还没有电台')
            .fontSize(16)
            .fontColor(COLOR_DIM)
          Button('刷新')
            .fontSize(14)
            .fontColor(COLOR_TEXT)
            .backgroundColor(COLOR_SURFACE_ALT)
            .borderRadius(20)
            .height(40)
            .margin({ top: 14 })
            .onClick(() => {
              this.loadRadio().catch((err: Error) => {
                this.homeError = err.message;
              });
            })
          Text('可在服务端网页版配置互联网电台后返回刷新。')
            .fontSize(12)
            .fontColor(COLOR_DIM)
            .margin({ top: 14 })
        }
        .layoutWeight(1)
        .width('100%')
        .justifyContent(FlexAlign.Center)
      } else {
        Row() {
          Text('共 ' + this.radioStations.length.toString() + ' 个电台')
            .fontSize(13)
            .fontColor(COLOR_DIM)
          Blank()
          Text('刷新')
            .fontSize(14)
            .fontColor(COLOR_ACCENT)
            .padding(6)
            .onClick(() => {
              this.loadRadio().catch((err: Error) => {
                this.homeError = err.message;
              });
            })
        }
        .width('100%')
        .padding({ left: 18, right: 18, bottom: 6 })
        List({ space: 8 }) {
          ForEach(this.radioStations, (station: Song, index: number) => {
            ListItem() {
              this.songRow(station, this.radioStations, index)
            }
          }, (station: Song, index: number) => 'r_' + station.id + '_' + index.toString())
        }
        .layoutWeight(1)
        .width('100%')
        .padding({ left: 16, right: 16, bottom: 10 })
        .scrollBar(BarState.Off)
      }
    }
    .width('100%')
    .layoutWeight(1)
  }

  @Builder
  settingField(label: string, value: string, hint: string, isPassword: boolean, isLan: boolean) {
    Column() {
      Text(label)
        .fontSize(13)
        .fontColor(COLOR_DIM)
        .width('100%')
        .margin({ bottom: 5 })
      // 直接读取 @State，确保异步恢复已保存配置后表单同步显示（@Builder 的普通值参数不会触发刷新）。
      TextInput({
        placeholder: hint,
        text: isLan ? this.editLan : (isPassword ? this.editPass : (label === '用户名' ? this.editUser : this.editWan))
      })
        .type(isPassword ? InputType.Password : InputType.Normal)
        .fontColor(COLOR_TEXT)
        .placeholderColor('#5F777A')
        .backgroundColor(COLOR_SURFACE)
        .borderRadius(12)
        .height(46)
        .width('100%')
        .onChange((text: string) => {
          if (isLan) {
            this.editLan = text;
          } else if (isPassword) {
            this.editPass = text;
          } else if (label === '用户名') {
            this.editUser = text;
          } else {
            this.editWan = text;
          }
        })
    }
    .width('100%')
    .margin({ bottom: 12 })
  }

  @Builder
  settingsTab() {
    Column() {
      this.pageHeader('设置')
      Scroll() {
        Column() {
          Text('音乐服务器')
            .fontSize(20)
            .fontWeight(FontWeight.Bold)
            .fontColor(COLOR_TEXT)
            .width('100%')
            .margin({ bottom: 4 })
        Text('支持 Subsonic / OpenSubsonic（Navidrome、Gonic 等）。内网优先，失败自动尝试外网。')
            .fontSize(13)
            .fontColor(COLOR_DIM)
            .lineHeight(20)
            .width('100%')
            .margin({ bottom: 18 })
          this.settingField('内网地址', this.editLan, 'http://192.168.1.10:4533', false, true)
          this.settingField('外网地址（可选）', this.editWan, 'https://music.example.com', false, false)
          this.settingField('用户名', this.editUser, 'Subsonic 用户名', false, false)
          this.settingField('密码', this.editPass, 'Subsonic 密码', true, false)
          if (this.homeError.length > 0) {
            Text(this.homeError)
              .fontSize(13)
              .fontColor(COLOR_ERROR)
              .width('100%')
              .margin({ bottom: 10 })
          }
          if (this.homeError.length === 0 && this.connected) {
            Text('连接成功 · 当前使用 ' + this.api.getBaseUrl())
              .fontSize(13)
              .fontColor(COLOR_ACCENT)
              .width('100%')
              .margin({ bottom: 10 })
          }
          Button(this.saveBusy ? '连接中…' : '保存并连接')
            .fontSize(16)
            .fontWeight(FontWeight.Medium)
            .fontColor('#052E23')
            .backgroundColor(COLOR_ACCENT)
            .borderRadius(24)
            .height(48)
            .width('100%')
            .enabled(!this.saveBusy)
            .onClick(() => {
              this.saveAndConnect().catch((err: Error) => {
                this.homeError = err.message;
              });
            })

          Column() {
            Text('关于 Lix\'s 音乐')
              .fontSize(15)
              .fontWeight(FontWeight.Bold)
              .fontColor(COLOR_TEXT)
              .width('100%')
              .margin({ bottom: 8 })
            Text('版本 1.0.1 · 原生 HarmonyOS · ArkTS / ArkUI · AVPlayer 音频 · AVSession 播控')
              .fontSize(13)
              .fontColor(COLOR_DIM)
              .lineHeight(21)
              .width('100%')
            Text('所有曲库、账号、播放数据只在你填写的服务器与本机之间传输，不接入任何第三方统计或广告 SDK。')
              .fontSize(13)
              .fontColor(COLOR_DIM)
              .lineHeight(21)
              .width('100%')
              .margin({ top: 6 })
          }
          .width('100%')
          .padding(16)
        .backgroundColor(COLOR_SURFACE)
          .borderRadius(14)
          .margin({ top: 24 })

          Column() {
            Text('隐私与举报')
              .fontSize(15)
              .fontWeight(FontWeight.Bold)
              .fontColor(COLOR_TEXT)
              .width('100%')
              .margin({ bottom: 8 })
            Text('隐私政策')
              .fontSize(13)
              .fontColor(COLOR_ACCENT)
              .width('100%')
              .onClick(() => {
                this.openPrivacyPolicy();
              })
            Text('查看 Lix\'s 音乐如何处理你的信息，以及同意或撤回同意的说明。')
              .fontSize(12)
              .fontColor(COLOR_DIM)
              .lineHeight(19)
              .width('100%')
              .margin({ top: 3, bottom: 12 })
            Text('举报与反馈邮箱')
              .fontSize(13)
              .fontColor(COLOR_DIM)
              .width('100%')
            Text(REPORT_EMAIL)
              .fontSize(15)
              .fontWeight(FontWeight.Medium)
              .fontColor(COLOR_ACCENT)
              .width('100%')
              .margin({ top: 4 })
            Text('如发现侵权内容、违法信息或应用功能问题，请发送邮件至上方邮箱，我们会在收到后及时核实处理。')
              .fontSize(12)
              .fontColor(COLOR_DIM)
              .lineHeight(19)
              .width('100%')
              .margin({ top: 8 })
          }
          .width('100%')
          .padding(16)
          .backgroundColor(COLOR_SURFACE)
          .borderRadius(14)
          .margin({ top: 12, bottom: 24 })
        }
        .width('100%')
        .padding({ left: 18, right: 18 })
      }
      .layoutWeight(1)
      .width('100%')
      .scrollBar(BarState.Off)
    }
    .width('100%')
    .layoutWeight(1)
  }

  @Builder
  miniBar() {
    if (this.hasSong && !this.showPlayer) {
      Row() {
        Column() {
          Text(this.currentSong !== null ? this.currentSong.title : '')
            .fontSize(14)
            .fontWeight(FontWeight.Medium)
            .fontColor(COLOR_TEXT)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(this.queueLength > 0 ? ('正在播放 · ' + (this.queueIndex + 1).toString() + '/' + this.queueLength.toString()) : '正在播放')
            .fontSize(11)
            .fontColor(COLOR_DIM)
            .margin({ top: 2 })
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)
        .onClick(() => {
          this.showPlayer = true;
        })
        Text(this.isPlaying ? '⏸' : '▶')
          .fontSize(24)
          .fontColor(COLOR_ACCENT)
          .padding({ left: 14, right: 14, top: 8, bottom: 8 })
          .onClick(() => {
            this.togglePlayback();
          })
        Text('⏭')
          .fontSize(21)
          .fontColor(COLOR_TEXT)
          .padding({ left: 6, right: 14, top: 8, bottom: 8 })
          .onClick(() => {
            if (this.castDeviceName.length > 0) {
              this.playerError = '投放中请先停止投放，再切换本机歌曲';
              return;
            }
            playerController.next().catch((err: Error) => {
              this.playerError = err.message;
            });
          })
      }
      .width('100%')
      .height(62)
      .padding({ left: 16, right: 10 })
      .backgroundColor(COLOR_SURFACE_ALT)
      .borderRadius(16)
      .margin({ left: 10, right: 10, bottom: 6 })
    }
  }

  @Builder
  bottomNav() {
    Row() {
      this.tabButton(0, '发现')
      this.tabButton(1, '曲库')
      this.tabButton(2, '电台')
      this.tabButton(3, '设置')
    }
    .width('100%')
    .backgroundColor('#0E171B')
    .border({ width: { top: 1 }, color: '#1C2E35' })
  }

  @Builder
  playerPage() {
    Column() {
      Row() {
        Text('⌄')
          .fontSize(30)
          .fontColor(COLOR_TEXT)
          .width(44)
          .height(44)
          .textAlign(TextAlign.Center)
          .onClick(() => {
            this.showPlayer = false;
          })
        Text('正在播放')
          .fontSize(15)
          .fontColor(COLOR_DIM)
          .layoutWeight(1)
          .textAlign(TextAlign.Center)
        Text(this.castDeviceName.length > 0 ? '投放中' : 'DLNA')
          .fontSize(13)
          .fontColor(this.castDeviceName.length > 0 ? COLOR_ACCENT : COLOR_TEXT)
          .width(64)
          .textAlign(TextAlign.Center)
          .onClick(() => {
            this.openDlnaPicker();
          })
      }
      .width('100%')
      .padding({ left: 8, right: 8, top: 4 })

      if (this.castDeviceName.length > 0) {
        Row() {
          Text('正在通过 DLNA 投放到 ' + this.castDeviceName)
            .fontSize(12)
            .fontColor(COLOR_ACCENT)
            .layoutWeight(1)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text('停止投放')
            .fontSize(13)
            .fontWeight(FontWeight.Medium)
            .fontColor(COLOR_TEXT)
            .padding({ left: 12, right: 12, top: 6, bottom: 6 })
            .backgroundColor(COLOR_SURFACE_ALT)
            .borderRadius(14)
            .onClick(() => {
              this.stopCastingAndResumeLocal();
            })
        }
        .width('100%')
        .padding({ left: 18, right: 18, top: 6, bottom: 2 })
      }

      if (this.currentSong === null) {
        Column() {
          Text('正在准备播放…')
            .fontSize(16)
            .fontColor(COLOR_DIM)
        }
        .layoutWeight(1)
        .justifyContent(FlexAlign.Center)
      } else {
        Column() {
          Text(this.currentSong.streamUrl.length > 0 ? '原生电台直播' : '原生音频 · AVPlayer')
            .fontSize(11)
            .fontColor(COLOR_ACCENT)
            .backgroundColor('#12352D')
            .borderRadius(8)
            .padding({ left: 10, right: 10, top: 4, bottom: 4 })
          Text(this.currentSong.title)
            .fontSize(24)
            .fontWeight(FontWeight.Bold)
            .fontColor(COLOR_TEXT)
            .textAlign(TextAlign.Center)
            .maxLines(2)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .margin({ top: 12 })
            .padding({ left: 24, right: 24 })
          Text(this.currentSong.artist)
            .fontSize(15)
            .fontColor(COLOR_DIM)
            .margin({ top: 6 })
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          if (this.currentSong.album.length > 0) {
            Text(this.currentSong.album)
              .fontSize(13)
              .fontColor('#6F8987')
              .margin({ top: 4 })
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
          }
        }
        .width('100%')
        .padding({ top: 12, bottom: 4 })
      }

      // 歌词区：同步词按时间高亮并居中滚动
      List({ space: 4, scroller: this.lyricScroller }) {
        if (this.lyricsLoading) {
          ListItem() {
            Text('歌词加载中…')
              .fontSize(15)
              .fontColor(COLOR_DIM)
              .width('100%')
              .textAlign(TextAlign.Center)
              .padding({ top: 60 })
          }
        } else if (this.lyrics.lines.length === 0) {
          ListItem() {
            Column() {
              Text(this.lyricsNote.length > 0 ? this.lyricsNote : '暂无歌词')
                .fontSize(15)
                .fontColor(COLOR_DIM)
              Text('歌词由你的音乐服务器提供')
                .fontSize(12)
                .fontColor('#5F777A')
                .margin({ top: 8 })
            }
            .width('100%')
            .padding({ top: 56 })
          }
        } else {
          ForEach(this.lyrics.lines, (line: LyricLine, index: number) => {
            ListItem() {
              Text(line.text)
                .fontSize(index === this.activeLyric ? 20 : 15.5)
                .fontWeight(index === this.activeLyric ? FontWeight.Bold : FontWeight.Regular)
                .fontColor(index === this.activeLyric ? COLOR_ACCENT : (line.timeSec < 0 ? '#AFC2C0' : '#78908F'))
                .width('100%')
                .textAlign(TextAlign.Center)
                .lineHeight(index === this.activeLyric ? 30 : 24)
                .padding({ top: index === this.activeLyric ? 10 : 5, bottom: index === this.activeLyric ? 10 : 5 })
            }
          }, (line: LyricLine, index: number) => 'l_' + index.toString() + '_' + line.text)
        }
      }
      .layoutWeight(1)
      .width('100%')
      .padding({ left: 18, right: 18 })
      .scrollBar(BarState.Off)
      .edgeEffect(EdgeEffect.Spring)

      if (this.playerError.length > 0) {
        Text(this.playerError)
          .fontSize(13)
          .fontColor(COLOR_ERROR)
          .width('100%')
          .textAlign(TextAlign.Center)
          .padding({ left: 18, right: 18, bottom: 4 })
      }
      if (this.lyricsNote.length > 0 && this.lyrics.lines.length > 0) {
        Text((this.lyrics.synced ? '同步歌词' : '纯文本歌词') + ' · ' + this.lyricsNote)
          .fontSize(11)
          .fontColor('#5F777A')
          .padding({ bottom: 2 })
      }

      Column() {
        Progress({
          value: this.positionMs > 0 ? this.positionMs : 0,
          total: this.durationMs > 0 ? this.durationMs : 1,
          type: ProgressType.Linear
        })
          .width('100%')
          .height(6)
          .color(COLOR_ACCENT)
          .backgroundColor('#263B40')
          .style({ strokeWidth: 4 })
        Row() {
          Text(formatTime(this.positionMs))
            .fontSize(12)
            .fontColor(COLOR_DIM)
          Blank()
          Text(formatTime(this.durationMs))
            .fontSize(12)
            .fontColor(COLOR_DIM)
        }
        .width('100%')
        .margin({ top: 6 })
      }
      .width('100%')
      .padding({ left: 24, right: 24, top: 6 })

      Row() {
        Button('上一首')
          .fontSize(14)
          .fontColor(COLOR_TEXT)
          .backgroundColor(COLOR_SURFACE)
          .borderRadius(20)
          .height(44)
          .onClick(() => {
            playerController.previous().catch((err: Error) => {
              this.playerError = err.message;
            });
          })
        Button(this.isPlaying ? '暂停' : '播放')
          .fontSize(18)
          .fontWeight(FontWeight.Bold)
          .fontColor('#052E23')
          .backgroundColor(COLOR_ACCENT)
          .borderRadius(32)
          .height(64)
          .width(120)
          .margin({ left: 16, right: 16 })
          .onClick(() => {
            this.togglePlayback();
          })
        Button('下一首')
          .fontSize(14)
          .fontColor(COLOR_TEXT)
          .backgroundColor(COLOR_SURFACE)
          .borderRadius(20)
          .height(44)
          .onClick(() => {
            if (this.castDeviceName.length > 0) {
              this.playerError = '投放中请先停止投放，再切换本机歌曲';
              return;
            }
            playerController.next().catch((err: Error) => {
              this.playerError = err.message;
            });
          })
      }
      .width('100%')
      .justifyContent(FlexAlign.Center)
      .padding({ top: 8, bottom: 18 })
    }
    .width('100%')
    .layoutWeight(1)
    .backgroundColor(COLOR_BG)
  }

  @Builder
  privacyDialogView() {
    Column() {
      Column() {
        Text('隐私保护指引')
          .fontSize(22)
          .fontWeight(FontWeight.Bold)
          .fontColor(COLOR_TEXT)
          .width('100%')
          .margin({ bottom: 14 })
        Text('欢迎使用 Lix\'s 音乐。我们非常重视你的隐私和个人信息保护。')
          .fontSize(14)
          .fontColor(COLOR_TEXT)
          .lineHeight(22)
          .width('100%')
        Text('1. 仅当你主动填写并点击「保存并连接」后，应用才在本机保存音乐服务器地址、用户名和登录凭据，用于连接你指定的服务器；我们不会将其上传到开发者或第三方。')
          .fontSize(13)
          .fontColor(COLOR_DIM)
          .lineHeight(21)
          .width('100%')
          .margin({ top: 12 })
        Text('2. 网络访问仅用于读取你服务器的曲库、封面、歌词、电台及播放音频；不接入广告、统计或推送 SDK，不采集通讯录、位置、相册或设备标识。')
          .fontSize(13)
          .fontColor(COLOR_DIM)
          .lineHeight(21)
          .width('100%')
          .margin({ top: 8 })
        Text('3. 同意前不会连接服务器或读取已保存的账号。你可以随时在系统设置中撤回同意或清除应用数据。')
          .fontSize(13)
          .fontColor(COLOR_DIM)
          .lineHeight(21)
          .width('100%')
          .margin({ top: 8 })
        Text('查看完整的《Lix\'s 音乐隐私政策》')
          .fontSize(14)
          .fontWeight(FontWeight.Medium)
          .fontColor(COLOR_ACCENT)
          .width('100%')
          .margin({ top: 14 })
          .onClick(() => {
            this.openPrivacyPolicy();
          })
        Row() {
          Button('不同意并退出')
            .fontSize(14)
            .fontColor(COLOR_TEXT)
            .backgroundColor(COLOR_SURFACE_ALT)
            .borderRadius(22)
            .height(44)
            .layoutWeight(1)
            .onClick(() => {
              this.declinePrivacyPolicy();
            })
          Button('同意并继续')
            .fontSize(15)
            .fontWeight(FontWeight.Bold)
            .fontColor('#052E23')
            .backgroundColor(COLOR_ACCENT)
            .borderRadius(22)
            .height(44)
            .layoutWeight(1)
            .margin({ left: 12 })
            .onClick(() => {
              this.agreePrivacyPolicy().catch((err: Error) => {
                this.homeError = err.message;
              });
            })
        }
        .width('100%')
        .margin({ top: 20 })
      }
      .width('88%')
      .constraintSize({ maxWidth: 500 })
      .padding(24)
      .backgroundColor(COLOR_SURFACE)
      .borderRadius(20)
      .border({ width: 1, color: '#2D4A4A' })
    }
    .width('100%')
    .height('100%')
    .justifyContent(FlexAlign.Center)
    .alignItems(HorizontalAlign.Center)
    .backgroundColor(COLOR_BG)
  }

  @Builder
  dlnaPickerView() {
    Column() {
      Column() {
        Row() {
          Text('DLNA 无线投放')
            .fontSize(21)
            .fontWeight(FontWeight.Bold)
            .fontColor(COLOR_TEXT)
            .layoutWeight(1)
          Text('✕')
            .fontSize(18)
            .fontColor(COLOR_DIM)
            .padding(8)
            .onClick(() => {
              this.castPicker = false;
            })
        }
        .width('100%')
        Text('发现局域网内的音箱、功放与电视，将音频直接推送到设备播放。')
          .fontSize(13)
          .fontColor(COLOR_DIM)
          .lineHeight(20)
          .width('100%')
          .margin({ bottom: 12 })
        if (this.castScanning) {
          Column() {
            LoadingProgress()
              .width(36)
              .height(36)
              .color(COLOR_ACCENT)
            Text('正在搜索 DLNA / UPnP 设备…')
              .fontSize(14)
              .fontColor(COLOR_TEXT)
              .margin({ top: 10 })
            Text('请保持设备开机并与手机连接同一局域网')
              .fontSize(12)
              .fontColor(COLOR_DIM)
              .margin({ top: 4 })
          }
          .width('100%')
          .padding({ top: 18, bottom: 22 })
        } else if (this.castDevices.length > 0) {
          List({ space: 8 }) {
            ForEach(this.castDevices, (device: DlnaDevice) => {
              ListItem() {
                Column() {
                  Text(device.name)
                    .fontSize(16)
                    .fontWeight(FontWeight.Medium)
                    .fontColor(COLOR_TEXT)
                    .width('100%')
                  if (device.model.length > 0) {
                    Text(device.model)
                      .fontSize(12)
                      .fontColor(COLOR_DIM)
                      .width('100%')
                      .margin({ top: 3 })
                  }
                }
                .width('100%')
                .padding(14)
                .backgroundColor(COLOR_SURFACE_ALT)
                .borderRadius(12)
                .onClick(() => {
                  this.castCurrentTo(device).catch((err: Error) => {
                    this.castError = err.message;
                  });
                })
              }
            }, (device: DlnaDevice, index: number) => 'dlna_' + index.toString() + '_' + device.udn + device.location)
          }
          .width('100%')
          .height(230)
          .scrollBar(BarState.Off)
          if (this.castError.length > 0) {
            Text(this.castError)
              .fontSize(13)
              .fontColor(COLOR_ERROR)
              .lineHeight(20)
              .width('100%')
              .margin({ top: 10 })
          }
          if (this.currentSong !== null) {
            Text('将投放：' + this.currentSong.title + ' — ' + this.currentSong.artist)
              .fontSize(12)
              .fontColor(COLOR_ACCENT)
              .width('100%')
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .margin({ top: 10 })
          }
        } else {
          Column() {
            Text('暂未发现 DLNA 设备')
              .fontSize(16)
              .fontColor(COLOR_TEXT)
            Text(this.castError.length > 0 ? this.castError : '请确认设备支持 DLNA/UPnP 投放并与手机处于同一 Wi-Fi。')
              .fontSize(13)
              .fontColor(COLOR_DIM)
              .lineHeight(20)
              .textAlign(TextAlign.Center)
              .width('100%')
              .margin({ top: 8 })
          }
          .width('100%')
          .padding({ top: 18, bottom: 20 })
        }
        Row() {
          Button('重新扫描')
            .fontSize(14)
            .fontColor(COLOR_TEXT)
            .backgroundColor(COLOR_SURFACE_ALT)
            .borderRadius(22)
            .height(44)
            .layoutWeight(1)
            .enabled(!this.castScanning)
            .onClick(() => {
              this.scanDlna().catch((err: Error) => {
                this.castError = err.message;
                this.castScanning = false;
              });
            })
          Button('关闭')
            .fontSize(14)
            .fontColor(COLOR_TEXT)
            .backgroundColor(COLOR_SURFACE_ALT)
            .borderRadius(22)
            .height(44)
            .layoutWeight(1)
            .margin({ left: 12 })
            .onClick(() => {
              this.castPicker = false;
            })
        }
        .width('100%')
        .margin({ top: 16 })
      }
      .width('90%')
      .constraintSize({ maxWidth: 520 })
      .padding(22)
      .backgroundColor(COLOR_SURFACE)
      .borderRadius(20)
      .border({ width: 1, color: '#2D4A4A' })
    }
    .width('100%')
    .height('100%')
    .justifyContent(FlexAlign.Center)
    .alignItems(HorizontalAlign.Center)
    .backgroundColor(COLOR_BG)
  }

  build() {
    Stack({ alignContent: Alignment.Center }) {
      Column() {
        if (this.showPlayer) {
          this.playerPage()
        } else {
          if (this.tab === 0) {
            this.discoverTab()
          } else if (this.tab === 1) {
            this.libraryTab()
          } else if (this.tab === 2) {
            this.radioTab()
          } else {
            this.settingsTab()
          }
          this.miniBar()
          this.bottomNav()
        }
      }
      .width('100%')
      .height('100%')
      .backgroundColor(COLOR_BG)
      if (this.privacyDialog) {
        this.privacyDialogView()
      }
      if (this.castPicker) {
        this.dlnaPickerView()
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(COLOR_BG)
  }
}
