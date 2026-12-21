import { media } from '@kit.MediaKit';
import { avSession } from '@kit.AVSessionKit';
import { backgroundTaskManager } from '@kit.BackgroundTasksKit';
import { common, wantAgent, WantAgent } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { ApiClient } from './ApiClient';
import { Lyrics, Song } from '../model/Models';

const BUNDLE_NAME: string = 'fun.lixs.subsonic.player';

/**
 * 原生鸿蒙播放控制器：
 * AVPlayer（NetworkKit HTTP 流） + AVSession（媒体元数据/播控中心/锁屏） +
 * BackgroundTasksKit 的 AUDIO_PLAYBACK 长时任务，使退后台后能继续播放。
 *
 * 状态机：idle → initialized → prepared → playing/paused → completed；
 * 每次切歌自增 generation，旧 AVPlayer 的迟到回调全部忽略。
 */
export class PlayerController {
  private api: ApiClient | null = null;
  private context: common.UIAbilityContext | null = null;
  private player: media.AVPlayer | null = null;
  private session: avSession.AVSession | null = null;
  private backgroundRunning: boolean = false;
  private generation: number = 0;

  queue: Song[] = [];
  index: number = -1;
  playing: boolean = false;
  positionMs: number = 0;
  durationMs: number = 0;
  lyrics: Lyrics = new Lyrics();

  onTrackChanged: ((song: Song) => void) | null = null;
  onPlayStateChanged: ((playing: boolean) => void) | null = null;
  onProgress: ((positionMs: number, durationMs: number) => void) | null = null;
  onError: ((message: string) => void) | null = null;

  setApi(api: ApiClient): void {
    this.api = api;
  }

  setContext(context: common.UIAbilityContext): void {
    this.context = context;
  }

  current(): Song | null {
    if (this.index >= 0 && this.index < this.queue.length) {
      return this.queue[this.index];
    }
    return null;
  }

  private notifyProgress(): void {
    if (this.onProgress !== null) {
      this.onProgress(this.positionMs, this.durationMs);
    }
  }

  private notifyPlayState(): void {
    if (this.onPlayStateChanged !== null) {
      this.onPlayStateChanged(this.playing);
    }
  }

  private notifyError(message: string): void {
    if (this.onError !== null) {
      this.onError(message);
    }
  }

  private async ensureSession(): Promise<void> {
    if (this.session !== null || this.context === null) {
      return;
    }
    try {
      let s: avSession.AVSession = await avSession.createAVSession(this.context, 'SubsonicPlayerHOS', 'audio');
      this.session = s;
      s.on('play', () => {
        this.resume().catch((err: BusinessError) => {
          console.error('AVSession play ' + err.code + ': ' + err.message);
        });
      });
      s.on('pause', () => {
        this.pause().catch((err: BusinessError) => {
          console.error('AVSession pause ' + err.code + ': ' + err.message);
        });
      });
      s.on('stop', () => {
        this.pause().catch((err: BusinessError) => {
          console.error('AVSession stop ' + err.code + ': ' + err.message);
        });
      });
      s.on('playNext', () => {
        this.next().catch((err: BusinessError) => {
          console.error('AVSession next ' + err.code + ': ' + err.message);
        });
      });
      s.on('playPrevious', () => {
        this.previous().catch((err: BusinessError) => {
          console.error('AVSession previous ' + err.code + ': ' + err.message);
        });
      });
      s.on('seek', (timeMs: number) => {
        this.seekTo(timeMs);
      });
      await s.activate();
    } catch (err) {
      this.session = null;
      console.error('AVSession unavailable: ' + JSON.stringify(err));
    }
  }

  private async updateSessionMetadata(): Promise<void> {
    let song: Song | null = this.current();
    if (this.session === null || song === null) {
      return;
    }
    try {
      let metadata: avSession.AVMetadata = {
        assetId: song.id,
        title: song.title,
        artist: song.artist,
        album: song.album,
        duration: this.durationMs
      };
      await this.session.setAVMetadata(metadata);
    } catch (err) {
      console.error('setAVMetadata failed: ' + JSON.stringify(err));
    }
  }

  private async updateSessionState(): Promise<void> {
    if (this.session === null) {
      return;
    }
    try {
      let state: avSession.PlaybackState = this.playing
        ? avSession.PlaybackState.PLAYBACK_STATE_PLAY
        : avSession.PlaybackState.PLAYBACK_STATE_PAUSE;
      let pb: avSession.AVPlaybackState = {
        state: state,
        speed: 1,
        position: {
          elapsedTime: this.positionMs,
          updateTime: Date.now()
        },
        duration: this.durationMs
      };
      await this.session.setAVPlaybackState(pb);
    } catch (err) {
      console.error('setAVPlaybackState failed: ' + JSON.stringify(err));
    }
  }

  private async startBackground(): Promise<void> {
    if (this.backgroundRunning || this.context === null) {
      return;
    }
    try {
      let info: wantAgent.WantAgentInfo = {
        wants: [
          {
            bundleName: BUNDLE_NAME,
            abilityName: 'EntryAbility'
          }
        ],
        operationType: wantAgent.OperationType.START_ABILITY,
        requestCode: 0,
        wantAgentFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG]
      };
      let agent: WantAgent = await wantAgent.getWantAgent(info);
      await backgroundTaskManager.startBackgroundRunning(this.context,
        backgroundTaskManager.BackgroundMode.AUDIO_PLAYBACK, agent);
      this.backgroundRunning = true;
    } catch (err) {
      // 某些设备/权限模型下长时任务可能被拒绝，前台播放仍可继续。
      console.error('startBackgroundRunning failed: ' + JSON.stringify(err));
    }
  }

  private async stopBackground(): Promise<void> {
    if (!this.backgroundRunning || this.context === null) {
      return;
    }
    this.backgroundRunning = false;
    try {
      await backgroundTaskManager.stopBackgroundRunning(this.context);
    } catch (err) {
      console.error('stopBackgroundRunning failed: ' + JSON.stringify(err));
    }
  }

  private async handleState(state: string, player: media.AVPlayer, gen: number): Promise<void> {
    if (gen !== this.generation) {
      return;
    }
    if (state === 'initialized') {
      try {
        await player.prepare();
      } catch (err) {
        this.notifyError('准备音频失败');
      }
    } else if (state === 'prepared') {
      if (gen !== this.generation) {
        return;
      }
      if (player.duration > 0) {
        this.durationMs = player.duration;
      }
      await this.updateSessionMetadata();
      this.notifyProgress();
      if (this.playing) {
        try {
          await player.play();
        } catch (err) {
          this.notifyError('开始播放失败');
        }
      }
    } else if (state === 'playing') {
      this.playing = true;
      this.notifyPlayState();
      await this.updateSessionState();
      await this.startBackground();
    } else if (state === 'paused') {
      this.playing = false;
      this.notifyPlayState();
      await this.updateSessionState();
      await this.stopBackground();
    } else if (state === 'completed') {
      await this.onTrackCompleted(gen);
    } else if (state === 'error') {
      this.playing = false;
      this.notifyPlayState();
      await this.updateSessionState();
      this.notifyError('音频流播放失败，请检查歌曲格式或网络');
    }
  }

  private async onTrackCompleted(gen: number): Promise<void> {
    if (gen !== this.generation) {
      return;
    }
    if (this.index + 1 < this.queue.length) {
      this.index++;
      await this.loadCurrent(true);
    } else {
      this.playing = false;
      this.positionMs = this.durationMs;
      this.notifyPlayState();
      this.notifyProgress();
      await this.updateSessionState();
      await this.stopBackground();
    }
  }

  private async loadCurrent(autoPlay: boolean): Promise<void> {
    let song: Song | null = this.current();
    if (song === null) {
      return;
    }
    let gen: number = ++this.generation;
    this.playing = autoPlay;
    this.positionMs = 0;
    this.durationMs = song.durationSec > 0 ? song.durationSec * 1000 : 0;
    if (this.onTrackChanged !== null) {
      this.onTrackChanged(song);
    }
    this.notifyPlayState();
    this.notifyProgress();

    let old: media.AVPlayer | null = this.player;
    this.player = null;
    if (old !== null) {
      try {
        await old.release();
      } catch (err) {
        console.error('release old player failed');
      }
    }
    if (gen !== this.generation) {
      return;
    }

    let url: string = song.streamUrl;
    if (url.length === 0 && this.api !== null) {
      url = this.api.streamUrl(song.id);
    }
    if (url.length === 0) {
      this.playing = false;
      this.notifyPlayState();
      this.notifyError('无法构造音频地址：请检查服务器地址或歌曲 ID');
      return;
    }

    await this.ensureSession();
    await this.updateSessionMetadata();
    try {
      let p: media.AVPlayer = await media.createAVPlayer();
      if (gen !== this.generation) {
        await p.release();
        return;
      }
      this.player = p;
      p.on('stateChange', (state: string) => {
        this.handleState(state, p, gen).catch((err: BusinessError) => {
          console.error('state handler failed: ' + err.message);
        });
      });
      p.on('timeUpdate', (timeMs: number) => {
        if (gen !== this.generation) {
          return;
        }
        this.positionMs = timeMs;
        if (this.playing) {
          this.notifyProgress();
          this.updateSessionState().catch((err: BusinessError) => {
            console.error('update session position failed: ' + err.message);
          });
        }
      });
      p.on('durationUpdate', (durationMs: number) => {
        if (gen !== this.generation) {
          return;
        }
        if (durationMs > 0) {
          this.durationMs = durationMs;
          this.notifyProgress();
        }
      });
      p.on('error', (err: BusinessError) => {
        if (gen !== this.generation) {
          return;
        }
        this.playing = false;
        this.notifyPlayState();
        this.notifyError('播放错误 ' + err.code + ': ' + err.message);
      });
      // 设置网络 URL 后进入 initialized；随后由 stateChange 驱动 prepare/play。
      p.url = url;
    } catch (err) {
      this.playing = false;
      this.notifyPlayState();
      this.notifyError('创建原生播放器失败');
    }
  }

  async playList(songs: Song[], startIndex: number): Promise<void> {
    if (songs.length === 0) {
      return;
    }
    this.queue = songs.slice();
    this.index = Math.max(0, Math.min(startIndex, this.queue.length - 1));
    await this.loadCurrent(true);
  }

  async pause(): Promise<void> {
    this.playing = false;
    this.notifyPlayState();
    let p: media.AVPlayer | null = this.player;
    if (p !== null && (p.state === 'playing' || p.state === 'prepared')) {
      try {
        await p.pause();
      } catch (err) {
        console.error('pause failed');
      }
    } else {
      await this.updateSessionState();
    }
  }

  async resume(): Promise<void> {
    let p: media.AVPlayer | null = this.player;
    if (p === null) {
      return;
    }
    if (p.state === 'completed' || p.state === 'error' || p.state === 'stopped') {
      await this.loadCurrent(true);
      return;
    }
    this.playing = true;
    this.notifyPlayState();
    if (p.state === 'paused' || p.state === 'prepared') {
      try {
        await p.play();
      } catch (err) {
        this.playing = false;
        this.notifyPlayState();
        this.notifyError('继续播放失败');
      }
    }
    await this.updateSessionState();
  }

  toggle(): void {
    if (this.playing) {
      this.pause().catch((err: BusinessError) => {
        console.error('toggle pause ' + err.message);
      });
    } else {
      this.resume().catch((err: BusinessError) => {
        console.error('toggle resume ' + err.message);
      });
    }
  }

  async next(): Promise<void> {
    if (this.queue.length === 0) {
      return;
    }
    if (this.index + 1 < this.queue.length) {
      this.index++;
      await this.loadCurrent(true);
    } else {
      this.positionMs = 0;
      if (this.player !== null) {
        this.player.seek(0);
      }
      await this.resume();
    }
  }

  async previous(): Promise<void> {
    if (this.queue.length === 0) {
      return;
    }
    if (this.positionMs > 3000 || this.index <= 0) {
      this.seekTo(0);
      return;
    }
    this.index--;
    await this.loadCurrent(true);
  }

  seekTo(timeMs: number): void {
    if (this.player === null) {
      return;
    }
    let target: number = Math.max(0, this.durationMs > 0
      ? Math.min(timeMs, this.durationMs) : timeMs);
    try {
      this.player.seek(target);
      this.positionMs = target;
      this.notifyProgress();
      this.updateSessionState().catch((err: BusinessError) => {
        console.error('seek session update ' + err.message);
      });
    } catch (err) {
      console.error('seek failed');
    }
  }

  async releaseAll(): Promise<void> {
    this.generation++;
    this.playing = false;
    let old: media.AVPlayer | null = this.player;
    this.player = null;
    if (old !== null) {
      try {
        await old.release();
      } catch (err) {
        console.error('release player failed');
      }
    }
    await this.stopBackground();
    let s: avSession.AVSession | null = this.session;
    this.session = null;
    if (s !== null) {
      try {
        await s.deactivate();
        await s.destroy();
      } catch (err) {
        console.error('destroy session failed');
      }
    }
  }
}

/** 全局单例：UI 与 EntryAbility 共用，退后台时 AVPlayer 继续存活。 */
export const playerController: PlayerController = new PlayerController();
