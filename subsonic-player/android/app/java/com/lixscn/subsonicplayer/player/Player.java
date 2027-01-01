package com.lixscn.subsonicplayer.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;

import com.lixscn.subsonicplayer.player.bass.BassNative;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import com.lixscn.subsonicplayer.core.PlayLog;

import com.lixscn.subsonicplayer.core.Item;
import com.lixscn.subsonicplayer.core.Library;
import com.lixscn.subsonicplayer.core.SubsonicClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * 播放引擎（进程内单例）。
 *
 * 队列 / 播放模式 / 播放位置记忆都在这里；前台服务与通知栏只是它的展示层，
 * 因此 UI 可以直接观察本对象，不必绑定 Service。
 *
 * 播放模式：0 顺序播放（播完停止）1 随机 2 列表循环 3 单曲循环
 */
public class Player {

    private static final String TAG = "Player";
    private static final String PREF = "sp_player";
    /** 被杀后允许自动续播的时间窗：超过就不接（多半是用户早就关了） */
    private static final long AUTO_RESUME_WINDOW_MS = 5 * 60 * 1000L;

    public static final int MODE_SEQUENTIAL = 0;
    public static final int MODE_SHUFFLE = 1;
    public static final int MODE_REPEAT_ALL = 2;
    public static final int MODE_REPEAT_ONE = 3;

    private static Player sInst;

    public interface Listener {
        /** 切歌（含首次播放） */
        void onTrackChanged(Item song);

        /** 播放状态/进度变化（约 500ms 一次） */
        void onProgress(boolean playing, int positionMs, int durationMs);

        /** 队列内容变化 */
        void onQueueChanged();

        void onModeChanged(int mode);

        /** 播放出错（自动跳过或停止） */
        void onPlaybackError(String message);
    }

    /**
     * 音频焦点由 Player 自己持有（不放 Service）。
     *
     * 原因：直接点歌起播时 Service 可能还没创建完，把焦点申请放在 Service 里会有竞态，
     * 结果就是「媒体会话在播、进度在走，但系统不给声音」（实测 MIUI，dumpsys audio 里焦点栈为空）。
     * 因此申请动作前移到真正 start() 之前，且由 Player 独立完成。
     */
    private final AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean hasFocus;

    private boolean acquireFocus() {
        if (audioManager == null) return true;
        if (hasFocus) return true;
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            int result;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(new AudioManager.OnAudioFocusChangeListener() {
                            @Override
                            public void onAudioFocusChange(int change) {
                                handleFocusChange(change);
                            }
                        })
                        .build();
                result = audioManager.requestAudioFocus(focusRequest);
            } else {
                result = audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
            }
            hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        } catch (Exception e) {
            hasFocus = true;   // 焦点服务异常时不阻塞播放
        }
        return hasFocus;
    }

    private void abandonFocus() {
        if (!hasFocus) return;
        hasFocus = false;
        if (audioManager == null) return;
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(null);
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------- 息屏播放的 CPU 唤醒锁 ----------------

    /**
     * 播放期间持有 {@code PARTIAL_WAKE_LOCK}。
     *
     * <p>为什么需要：清单里本来就声明了 WAKE_LOCK 权限却从没用过。屏幕一关，某些 ROM
     * （实测 MIUI）会冻结后台进程或把 {@code Handler} 定时器拖到很晚 —— 音频还能从缓冲里出，
     * 但**心跳（每 500ms 的那个 Runnable）跑不动**，于是「一首放完不切下一首」，
     * 蓝牙车里最典型。持有唤醒锁能让心跳按时跑完。
     */
    private void acquireWake() {
        try {
            if (wakeLock == null) {
                android.os.PowerManager pm = (android.os.PowerManager)
                        appCtx.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "subsonic:playback");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable t) {
            PlayLog.w(TAG, "获取唤醒锁失败（不影响播放）", t);
        }
    }

    private void releaseWake() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
    }

    /** 每分钟写一行资源采样，便于真机被杀后核对线程/FD/Native 内存是否持续增长。 */
    private void logResourceSnapshotIfDue() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastResourceLogAt < 60_000L) return;
        lastResourceLogAt = now;
        int threads = -1;
        long rssKb = -1;
        int fds = -1;
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.FileReader("/proc/self/status"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("Threads:")) {
                    try { threads = Integer.parseInt(line.substring(8).trim()); } catch (Exception ignored) {}
                } else if (line.startsWith("VmRSS:")) {
                    try { rssKb = Long.parseLong(line.substring(6).trim().split("\\s+")[0]); } catch (Exception ignored) {}
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            String[] f = new java.io.File("/proc/self/fd").list();
            if (f != null) fds = f.length;
        } catch (Throwable ignored) {
        }
        long nativeMb = android.os.Debug.getNativeHeapAllocatedSize() / 1048576L;
        Runtime rt = Runtime.getRuntime();
        long javaMb = (rt.totalMemory() - rt.freeMemory()) / 1048576L;
        PlayLog.i(TAG, "资源采样 线程=" + threads + " FD=" + fds
                + " RSS=" + (rssKb < 0 ? "?" : String.valueOf(rssKb / 1024)) + "MB"
                + " Native=" + nativeMb + "MB Java=" + javaMb + "MB");
    }

    /**
     * 播放中每 15 秒存档一次（当前曲目 + 位置 + playing=true）。
     * 以前只在暂停/播完时存档：系统硬杀（AutoPowerKill）后读出来是旧曲且 playing=false，
     * autoResumeIfKilled() 直接跳过 → 表现为「放着放着被杀，之后再也接不上」。
     */
    private void maybeSavePlaybackState() {
        if (!playing || current() == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastStateSaveAt < 15000L) return;
        lastStateSaveAt = now;
        saveProgressOnly();
    }

    /**
     * 轻量播放进度存档（独立 SP 文件，几十字节）：每 15 秒同步写一次。
     * 不在这里重写队列 JSON —— 全部歌曲队列可达 400KB，15 秒写一次会持续占用主线程与闪存。
     */
    private void saveProgressOnly() {
        try {
            Item cur = current();
            String id = cur == null || cur.id == null ? "" : cur.id;
            String v = id + "\t" + index + "\t" + positionMs + "\t"
                    + System.currentTimeMillis() + "\t" + (playing ? "1" : "0");
            progressSp.edit().putString("progress", v).commit();
        } catch (Throwable ignored) {
        }
    }

    /** 网络中断/兜底下载也失败：保留断点与播放意图，等系统 onAvailable 回调后自动续播。 */
    private void markNetworkInterrupted(String message) {
        if (bassStream != 0) {
            double s = BassNative.nativePositionSec(bassStream);
            if (s >= 0) positionMs = (int) (s * 1000);
        }
        networkInterrupted = true;
        networkResumeMs = Math.max(0, positionMs);
        playing = false;
        buffering = false;
        preparing = false;
        main.removeCallbacks(ticker);
        releaseWake();
        notifyError(message);
        notifyProgress();
        PlayLog.w(TAG, "网络中断 → 等待网络恢复自动续播 song="
                + (current() == null ? "?" : current().id) + " pos=" + networkResumeMs);
    }

    /** 系统网络恢复（Library 的 onAvailable 回调，主线程）：若有因网络中断停下的播放则自动续播。 */
    private void handleNetworkAvailable() {
        if (!networkInterrupted || !playWhenReady || current() == null) return;
        if (playing || preparing || buffering) return;
        int pos = Math.max(0, networkResumeMs);
        PlayLog.w(TAG, "网络恢复 → 自动续播 song=" + current().id + " pos=" + pos);
        networkInterrupted = false;
        networkResumeMs = 0;
        notifyError("网络已恢复，正在续播…");
        startCurrent(pos);
    }


    private void handleFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            // 永久失去（别的 App 开始放）：不自动恢复
            PlayLog.w(TAG, "音频焦点：永久失去 → 暂停");
            hasFocus = false;
            focusAutoPaused = false;
            pause();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            // 临时失去（导航播报/来电/车机切源）：先暂停，**记住是自动暂停的**
            boolean wasPlaying = playing;
            PlayLog.w(TAG, "音频焦点：临时失去（导航播报/来电/车机切源）wasPlaying=" + wasPlaying);
            hasFocus = false;
            pause();
            focusAutoPaused = wasPlaying;
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            PlayLog.w(TAG, "音频焦点：被 duck（压低音量）");
            setDuckFactor(0.3f);
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            PlayLog.w(TAG, "音频焦点：恢复（focusAutoPaused=" + focusAutoPaused + "）");
            hasFocus = true;
            setDuckFactor(1f);
            if (focusAutoPaused) {
                focusAutoPaused = false;
                PlayLog.w(TAG, "音频焦点回来了，自动续播");
                resume();
            }
        }
    }

    private final Context appCtx;
    private final Library library;
    private final SharedPreferences sp;
    /** 轻量播放进度（独立 SP 文件）：定期写它，避免每 15 秒重写几百 KB 的队列 JSON。 */
    private final SharedPreferences progressSp;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new ArrayList<Listener>();
    private final Random random = new Random();

    private MediaPlayer mp;
    /** BASS 流句柄：非 0 = 当前曲目走 BASS 引擎（DSD/APE/WavPack/高码率 WAV·FLAC） */
    private long bassStream;
    /** BASS 输出设备是否已初始化（进程内一次即可） */
    private static boolean bassInited;
    /** 已用 BASS 重试过的曲目 id（同曲只兜底一次，避免死循环） */
    private String bassTriedTrackId = "";
    /** 连续多少拍进度没前进（识别系统解码器的「假播放」） */
    private int stalledTicks;
    /** BASS 断流检测计数与重试次数 */
    private int bassStallTicks;
    /** 连续"无法播放"的次数：用于自动跳歌时做上限保护，避免整库失效时疯狂跳 */
    private int consecutivePlayFailures;
    /** 是否已对本次 BASS 曲目做过"结束"收尾（防重复触发下一首） */
    private boolean bassCompletionHandled;
    private int bassRetryCount;
    /** BASS 建流线程（BASS_StreamCreateURL 会同步做 DNS/TCP/TLS，占主线程会 ANR，真机日志已抓到） */
    private final java.util.concurrent.ExecutorService bassExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    /** 下一首预取单独线程：绝不能让后台预取阻塞用户刚点的当前曲目建流。 */
    private final java.util.concurrent.ExecutorService preloadExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    /** 建流代次：切歌/停止时自增；后台建流回来对不上就丢弃这条流 */
    private int bassGen;
    /** 是否正在后台预取下一首（避免重复发起） */
    private boolean bassPreloading;
    /**
     * 正在后台建流的曲目 id。
     * 建流是异步的，这期间 {@code bassStream} 仍是 0；UI/通知栏/焦点回调此时再喊一次播放，
     * 就会再起一条流。真机日志抓到过 0.5 秒内起 8 次、把整页歌刷过去的「跳歌雪崩」，
     * 靠这个字段拦掉同曲重复起播。
     */
    private String bassPendingTrackId = "";
    /** 本曲因「网络类错误」重试了几次（切歌清零）：链路是抖的，重试往往就成了 */
    private int bassNetRetry;
    /** 上一拍读到的 BASS 位置：用于「已到末尾且不再前进」的兜底结束判定 */
    private int bassLastPos;
    /** 到末尾后连续没前进的拍数（约 2 秒 → 判曲目结束） */
    private int bassEndTicks;
    /**
     * 「位置冻住」的拍数：BASS 偶尔会**说在播（state=1）但位置不再前进**。
     * 服务端报的时长比实际音频长时尤其致命 —— nearEnd 永远不成立、st 又不是 0/3，
     * 于是曲尾分支和断流分支都不进，静默挂死（09-18 下午 6231/2561 疑似就是它）。
     */
    private int bassFrozenTicks;
    /** 预取代次：切歌/释放时自增；后台预取回来对不上就丢弃，避免留下野流 */
    private int preloadGen;
    /** 已经安排过「后台预下载」的曲目 id（MP4 家族用；失败也不重试，见 prefetchMp4） */
    private volatile String prefetchingTrackId = "";
    /**
     * 播放代次：每次真正起播（startCurrent）自增。后台「边播边存 / 预下载」只服务发起时那一次起播：
     * 用户连跳几首后，旧任务若不中止就会叠成 N 个下载线程，白耗流量电量还和当前流抢带宽
     * （2026-12-20 模拟器实测：6 秒切一首，9 首叠出 9 个后台下载，全部在跑且各占 ~163KB/s）。
     */
    private volatile int playbackEpoch;
    /** 最近一次 startCurrent 的曲目 id：同一首切网续播/重新起播时，旧的后台缓存任务可以继续 */
    private volatile String playbackSongId = "";
    /** 预取失败的曲目与时刻：曲尾那 15 秒里心跳每拍都会调 preloadNext，失败要退避，别反复砸网络 */
    private volatile String prefetchFailedTrackId = "";
    private volatile long prefetchFailedAt;
    /** 「边播边存 / 前台下载」进度：曲目 id + 已下载字节 + 总字节（进度条/浮层用） */
    private volatile String cacheSongId = "";
    private volatile int cacheDownloaded;
    private volatile int cacheTotal;
    /** 当前下载速度（字节/秒），给浮层显示「1.2 MB/s · 剩余 N 分」 */
    private volatile int cacheBps;
    /** 当前「用户正等着听」的前台下载曲目 id：后台预取看到它就让位 */
    private volatile String foregroundDownloadId = "";
    /** 当前 BASS URL 流若由本地边下边播代理提供，记录其 URL 以便释放时注销；不是代理流则空。 */
    private volatile String currentProxyUrl = "";
    /** 当前 BASS URL 流是否用 BASS_STREAM_BLOCK（仅本地代理边下边播阶段）：不可 seek、不整首占 Native。 */
    private volatile boolean currentStreamBlocking;
    /** 因网络中断停止时置 true：保留断点与播放意图，网络恢复后自动续播（用户手动暂停不会触发）。 */
    private volatile boolean networkInterrupted;
    /** 网络中断时的曲目位置（毫秒），网络恢复后从这里续播。 */
    private volatile int networkResumeMs;
    /** 上次播放中自动存档的时刻（elapsedRealtime），每 15 秒写一次，保证被杀后能恢复到当前曲目/位置。 */
    private volatile long lastStateSaveAt;
    /** 代理 BLOCK 流阶段的续播/拖动目标位置；下载完成切本地文件流后跳到该位置（BLOCK 流本身不可 seek）。 */
    private volatile int pendingProxySeekMs;
    /** 每次发起「边下边播写盘」递增；旧任务收尾时不能清掉新任务的进度/唤醒锁。 */
    private volatile int progressiveSeq;
    /** 当前正在写盘的前台下载状态：切歌 / 切网重启时取消它，让新任务立即接管 .part 断点。 */
    private volatile LocalCacheProxy.DownloadState activeProgressiveState;
    /** 前台「先下载后播」期间的 CPU 唤醒锁（慢速下载可能持续几分钟，息屏不能被休眠打断） */
    private android.os.PowerManager.WakeLock downloadWake;

    private void acquireDownloadWake() {
        try {
            if (downloadWake == null) {
                android.os.PowerManager pm = (android.os.PowerManager)
                        appCtx.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                downloadWake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,
                        "subsonic:download");
                downloadWake.setReferenceCounted(false);
            }
            if (!downloadWake.isHeld()) downloadWake.acquire();
        } catch (Throwable t) {
            PlayLog.w(TAG, "获取下载唤醒锁失败（不影响下载）", t);
        }
    }

    private void releaseDownloadWake() {
        try {
            if (downloadWake != null && downloadWake.isHeld()) downloadWake.release();
        } catch (Throwable ignored) {
        }
    }


    /** 移动网络下播放「下载后播」的大文件前先问用户（值同 LARGE_FILE_BYTES，避免前向引用） */
    private static final long METERED_CONFIRM_BYTES = 32L * 1024 * 1024;
    /** 用户已确认过「移动网络也要下」的曲目 id */
    private String meteredConfirmedTrackId = "";
    /** 正在等确认框的曲目 id（防重复弹窗） */
    private String meteredPendingTrackId = "";
    private UiCallback uiCallback;

    /** 播放器需要界面配合的少数场景（目前只有「移动网络大文件确认」） */
    public interface UiCallback {
        /**
         * 弹「移动网络下大文件需先下载」确认框。
         *
         * @return true = 已弹出；false = 当前没有可用界面（后台等），调用方自行降级
         */
        boolean confirmMeteredDownload(Item song, long bytes, Runnable onContinue, Runnable onCancel);
    }

    public void setUiCallback(UiCallback cb) {
        this.uiCallback = cb;
    }

    /** 预取的下一首（BASS 流句柄 + 曲目 id）：后台先缓冲好，切歌时直接接管 */
    private long bassNextStream;
    private String bassNextTrackId = "";
    private final List<Item> queue = new ArrayList<Item>();
    private int index = -1;
    private int mode = MODE_SEQUENTIAL;
    private boolean preparing;
    private boolean playWhenReady;
    private boolean playing;
    /**
     * 是否正在缓冲（已发起 prepareAsync、还没 prepared）。
     * 蜂窝网络经反代回源时首播要几秒，界面必须显示出来，否则用户会以为「点了没声音」。
     */
    private volatile boolean buffering;
    /** 已经为该曲目做过一次「换地址重试」，避免失败后无限重试 */
    private String retriedTrackId = "";
    private int durationMs;
    private int positionMs;
    private int volumePercent = 100;
    /** 临时压低系数（音频焦点被 duck 时用，不写入设置） */
    private float duckFactor = 1f;
    /** 播放期间的 CPU 唤醒锁（屏幕关闭时保证心跳能按时跑） */
    private android.os.PowerManager.WakeLock wakeLock;
    /** 暂停后 BASS 仍会把整首高码率文件留在 native 堆；延时释放，恢复时按原位置重开。 */
    private static final long PAUSE_RELEASE_DELAY_MS = 30_000L;
    private long lastResourceLogAt;
    private final Runnable releasePausedStream = new Runnable() {
        @Override
        public void run() {
            if (playing || playWhenReady || current() == null) return;
            if (bassStream == 0 && mp == null) {
                if (preparing || buffering) main.postDelayed(this, PAUSE_RELEASE_DELAY_MS);
                return;
            }
            int savedPos = positionMs;
            releasePlayer();
            bassPendingTrackId = "";
            PlayLog.w(TAG, "暂停已超过 30 秒 → 释放解码器/流缓存 song="
                    + (current() == null ? "?" : current().id) + " pos=" + savedPos);
            lastResourceLogAt = 0;
            logResourceSnapshotIfDue();
            notifyProgress();
        }
    };
    /**
     * 是「因临时失去音频焦点」而自动暂停的：焦点回来时自动续播。
     * 车机场景最常见（导航播报、来电、切了一下收音机），以前焦点回来**不会**续播，音乐就一直停着。
     */
    private boolean focusAutoPaused;
    private boolean scrobbledCurrent;
    private int restoreSeekMs;
    /** 随机模式的历史顺序，保证「上一首」可用 */
    private final List<Integer> shuffleHistory = new ArrayList<Integer>();

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            logResourceSnapshotIfDue();
            maybeSavePlaybackState();
            if (bassStream != 0) {
                // BASS 引擎：位置/时长直接从 BASS 读，其余上报链路完全复用
                positionMs();
                durationMs();
                // 断流检测：网络中断时 BASS 会把流置为 STOPPED(0)，网速跟不上则是 STALLED(3)。
                // 只要还没播到曲尾，就自动重连并从断点续播（最多 3 次）。
                int st = BassNative.nativeState(bassStream);
                // 曲尾判定窗口给到 3 秒：BASS 的位置读数会跳、断流时还会停在最后一两秒不动，
                // 窗口太窄（原来 1.5s）就会「差一点点没进曲尾」→ 既不判结束也不走断流分支。
                boolean nearEnd = durationMs > 0 && positionMs >= durationMs - 3000;
                // 「位置冻住」计数：位置没前进就累计（>0 才计，避免刚起播时位置还是 0 被误判）
                if (positionMs > 0 && positionMs <= bassLastPos) {
                    bassFrozenTicks++;
                } else {
                    bassFrozenTicks = 0;
                }
                // 曲目自然结束：BASS 没有 onCompletion 回调（MediaPlayer 才有），
                // 所以必须在这里补上收尾逻辑 —— 否则播完就停在那，不会自动下一首。
                //
                // ⚠️ 只判 st==0 是不够的（真机 2026-09-17 的日志抓到了漏判）：
                // 歌放完时 BASS 有时停在 STALLED(3)（在等一个永远不会再来的数据包），
                // 而下面的断流分支又故意跳过 nearEnd —— 两条分支都不触发，
                // 界面就永远停在最后一秒、不切歌（用户反馈「不会自动下一首」）。
                // 兜底：已经到末尾，且连续 4 拍（约 2 秒）位置不再前进 → 判结束。
                if (nearEnd && !bassCompletionHandled && bassStream != 0) {
                    if (st == 0) {
                        bassEndTicks = 4;                    // BASS 自己说停了，直接判结束
                    } else if (positionMs > bassLastPos) {
                        bassEndTicks = 0;                    // 还在走，正常播
                    } else {
                        bassEndTicks++;
                    }
                    if (bassEndTicks >= 4) {
                        bassCompletionHandled = true;
                        PlayLog.w(TAG, "BASS 曲目结束 → 按模式切下一首 st=" + st
                                + " pos=" + positionMs + "/" + durationMs);
                        main.removeCallbacks(ticker);
                        onTrackFinished();
                        return;
                    }
                } else {
                    bassEndTicks = 0;
                }
                bassLastPos = positionMs;
                // ② 冻在末尾（含「服务端时长比实际长」的情况）：约 6 秒没前进就判结束、切下一首。
                //    没有这条时，这类歌会「BASS 说在播、位置不动、也不切歌」静默停在那里。
                if (!bassCompletionHandled && bassStream != 0 && bassFrozenTicks >= 12
                        && durationMs > 0 && positionMs >= Math.max(5000, durationMs - 15000)) {
                    bassCompletionHandled = true;
                    PlayLog.w(TAG, "位置在曲尾冻住约 6 秒 → 判结束切下一首 pos=" + positionMs
                            + "/" + durationMs + " st=" + st);
                    main.removeCallbacks(ticker);
                    onTrackFinished();
                    return;
                }
                // ③ 中段冻住（st 还是 1）：按断流处理，走下面的重连
                // ★ st：0=STOPPED 1=PLAYING **2=STALLED** 3=PAUSED（以前这里写 st==3，
                //   把「暂停」当「卡顿」，真正的卡顿(2)永远匹配不到 → 断流重连形同虚设）
                boolean stalled = (bassStream != 0) && BassNative.nativeIsStalled(bassStream);
                boolean blockingProxy = currentStreamBlocking;
                if ((!nearEnd && (st == 0 || stalled)) || (!nearEnd && bassFrozenTicks >= 12)) {
                    bassStallTicks++;
                    // 代理 BLOCK 流：上游按播放进度限速供货，慢网时会 STALLED，但这只是等数据。
                    // 绝不能像普通 URL 流那样 2 秒就重建（会让下载线程反复重来、丢掉断点）。
                    // 正常/断网都由下载线程收尾（成功切本地流 / 失败置 networkInterrupted 等网络恢复），
                    // 这里仅在持续 3 分钟仍无任何结果时兜底重连一次。
                    int stallLimit = blockingProxy ? 360 : 4;
                    if (bassStallTicks >= stallLimit) {           // 普通流约 2 秒；代理流约 180 秒
                        bassStallTicks = 0;
                        Item sc = current();
                        if (blockingProxy && networkInterrupted) {
                            PlayLog.w(TAG, "代理流等待网络恢复中，跳过断流重连 song="
                                    + (sc == null ? "?" : sc.id));
                        } else if (sc != null && bassRetryCount < 3) {
                            bassRetryCount++;
                            final int resumeAt = Math.max(0, positionMs);
                            final int attempt = bassRetryCount;
                            final Item retrySong = sc;
                            PlayLog.w(TAG, "BASS 断流，重连第 " + attempt + " 次 pos=" + resumeAt + " state=" + st);
                            restoreSeekMs = resumeAt;
                            pendingProxySeekMs = resumeAt;
                            if (attempt == 1) {
                                // 第一轮先换地址：切网（出门/回家）后旧地址多半不可达，原地重试只是白等。
                                notifyError("网络中断，正在切换地址重连…");
                                library.reconnectAlternate(new Library.Done<Boolean>() {
                                    @Override
                                    public void ok(Boolean switched) {
                                        PlayLog.w(TAG, "断流重连：换地址"
                                                + (switched != null && switched.booleanValue() ? "成功" : "无备选")
                                                + " song=" + retrySong.id);
                                        startWithBass(retrySong, urlFor(retrySong));
                                    }

                                    @Override
                                    public void fail(String message) {
                                        startWithBass(retrySong, urlFor(retrySong));
                                    }
                                });
                            } else {
                                notifyError("网络中断，正在重连（第 " + attempt + "/3 次）…");
                                startWithBass(retrySong, urlFor(retrySong));
                            }
                            return;
                        } else if (sc != null && bassRetryCount >= 3) {
                            bassRetryCount = 4;          // 只兜底/提示一次
                            // 流式重连失败 ≠ 这首不能放：很多网络只是持续抖动，整段下载（缓存）反而能成。
                            PlayLog.w(TAG, "BASS 重连失败，改为整段下载兜底 song=" + sc.id);
                            notifyError("网络不稳，正在整段下载后播放…");
                            downloadThenPlay(sc, urlFor(sc));
                            return;
                        }
                    }
                } else {
                    bassStallTicks = 0;
                }
                maybeScrobble();
                // 这两步各自都不该把心跳带走：一旦抛出，后面的 postDelayed 就不执行了 → 心跳永久停摆
                try {
                    preloadNext();
                } catch (Throwable t) {
                    PlayLog.w(TAG, "预取异常（忽略）", t);
                }
                notifyProgress();
                // ★ 只要这条 BASS 流还活着就继续心跳。以前写的是 if (isPlaying())，
                //   而 BASS 在「曲尾 / 卡顿」时返回 STOPPED(0)/STALLED(3) → isPlaying() 为 false
                //   → 心跳当场停摆：既不会「播完切下一首」，断流也永远等不到重连。
                //   真机 2026-09-18 早上的蓝牙场景就是它（08:54 卡住后一直不切歌，
                //   直到 09:10 用户点亮屏幕触发 resume() 才补上「下一首」）。
                if (bassStream != 0 || buffering) {
                    main.removeCallbacks(this);      // 保证只有一份在排队
                    main.postDelayed(this, tickIntervalMs());
                }
                return;
            }
            if (mp != null && playing) {
                try {
                    int prevPos = positionMs;
                    positionMs = mp.getCurrentPosition();
                    // 停滞检测：报在播放但进度不动（约 3 秒）→ 判定为「假播放」，
                    // 改用 BASS 重试。系统解码器对 DSD 转出来的 WAV 就是这个症状。
                    if (positionMs <= prevPos && positionMs < 3000) {
                        stalledTicks++;
                        if (stalledTicks >= 6 && BassNative.available()) {
                            Item sc = current();
                            if (sc != null && !bassTriedTrackId.equals(sc.id)) {
                                bassTriedTrackId = sc.id;
                                stalledTicks = 0;
                                String su = urlFor(sc);
                                PlayLog.w(TAG, "进度停滞，改用 BASS song=" + sc.id + " suffix=" + FormatSupport.suffixOf(sc));
                                if (su != null && su.length() > 0) { startWithBass(sc, su); return; }
                            }
                        }
                    } else {
                        stalledTicks = 0;
                    }
                    if (durationMs <= 0) {
                        int d = mp.getDuration();
                        if (d > 0) durationMs = d;
                    }
                } catch (Exception ignored) {
                }
                maybeScrobble();
                notifyProgress();
                main.postDelayed(this, tickIntervalMs());
            }
        }
    };

    /**
     * 心跳间隔：**只在「息屏 + 曲子中段」降频到 1500ms**，其余仍是 500ms。
     *
     * <p>为什么不能一刀切降频：曲尾判定与断流重连都靠心跳计数（4 拍），
     * 1.5 秒一拍的话「这首歌放完」最坏要等 6 秒才切下一首 —— 用户会听出空档。
     * 所以临近曲尾（剩 <8 秒）和缓冲等待时照旧 500ms，只有长时间息屏听歌的
     * 「安稳中段」才降频，能省掉大部分唤醒与 JNI 往返（CPU 时间是除射频外最大项）。
     */
    private int tickIntervalMs() {
        if (durationMs > 0 && durationMs - positionMs < 8000) return 500;   // 快到了：判结束要快
        if (buffering) return 500;                                          // 等网络：要快点恢复
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    appCtx.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return 1500;             // 息屏中段：省电
        } catch (Throwable ignored) {
        }
        return 500;
    }
    private Player(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
        this.library = Library.get(appCtx);
        this.sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        this.progressSp = appCtx.getSharedPreferences("sp_progress", Context.MODE_PRIVATE);
        this.audioManager = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
        this.mode = library.settings().playMode();
        this.volumePercent = library.settings().volume();
        // 切网后地址可能已被 Library 换掉（方案 A：只在当前地址真的不可用时才换）：
        // 正在播的那条流还挂在旧地址上，必须用新地址断点续播。
        library.setAddressListener(new Library.AddressListener() {
            @Override
            public void onAddressChanged(String url, long latencyMs) {
                handleAddressChanged(url, latencyMs);
            }
        });
        // 网络从不可达恢复时（切网 / 信号回来）：自动续上因网络中断停下的播放。
        library.setNetworkListener(new Library.NetworkListener() {
            @Override
            public void onNetworkAvailable() {
                handleNetworkAvailable();
            }
        });
    }

    public static synchronized Player get(Context ctx) {
        if (sInst == null) sInst = new Player(ctx);
        return sInst;
    }

    /** 已有实例时取用（服务/UI 都可能先到），不存在则用 ctx 创建 */
    public static synchronized Player peek() {
        return sInst;
    }

    // ---------------- 监听 ----------------

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyTrack() {
        final Item cur = current();
        for (final Listener l : new ArrayList<Listener>(listeners)) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    l.onTrackChanged(cur);
                }
            });
        }
    }

    private void notifyProgress() {
        final boolean p = playing;
        final int pos = positionMs;
        final int dur = durationMs;
        for (final Listener l : new ArrayList<Listener>(listeners)) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    l.onProgress(p, pos, dur);
                }
            });
        }
    }

    private void notifyQueue() {
        for (final Listener l : new ArrayList<Listener>(listeners)) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    l.onQueueChanged();
                }
            });
        }
    }

    private void notifyMode() {
        final int m = mode;
        for (final Listener l : new ArrayList<Listener>(listeners)) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    l.onModeChanged(m);
                }
            });
        }
    }

    private void notifyError(final String msg) {
        for (final Listener l : new ArrayList<Listener>(listeners)) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    l.onPlaybackError(msg);
                }
            });
        }
    }

    // ---------------- 状态读取 ----------------

    public List<Item> queue() {
        return queue;
    }

    public int index() {
        return index;
    }

    public Item current() {
        if (index < 0 || index >= queue.size()) return null;
        return queue.get(index);
    }

    public boolean isPlaying() {
        if (bassStream != 0) return BassNative.nativeState(bassStream) == 1;   // 1 = BASS_ACTIVE_PLAYING
        return playing;
    }

    /** 是否正在缓冲（首播等待网络时 UI 应显示提示） */
    public boolean isBuffering() {
        if (bassStream != 0) return BassNative.nativeIsStalled(bassStream);
        return buffering;
    }

    /**
     * 是否是**直连流地址**的条目（互联网电台）：播放走 {@link Item#streamUrl}，
     * 跳过 scrobble / 边播边存 / 预取这些「服务端歌曲」才有的逻辑。
     */
    private static boolean isDirect(Item it) {
        return it != null && it.streamUrl != null && it.streamUrl.length() > 0;
    }

    /** 取某条目的流地址：直连流用自带地址，其余走服务端 stream 端点。 */
    private String urlFor(Item it) {
        if (it == null) return "";
        return isDirect(it) ? it.streamUrl : library.streamUrl(it.id);
    }

    /** 播放上报：直连流（电台）没有服务端曲目 id，直接跳过。 */
    private void scrobble(Item item, boolean submission) {
        if (item == null || isDirect(item)) return;
        if (item.id == null || item.id.length() == 0) return;
        library.scrobble(item.id, submission);
    }

    public int positionMs() {
        if (bassStream != 0) {
            double s = BassNative.nativePositionSec(bassStream);
            if (s >= 0) positionMs = (int) (s * 1000);
        }
        return positionMs;
    }

    public int durationMs() {
        if (bassStream != 0) {
            double s = BassNative.nativeDurationSec(bassStream);
            if (s > 0) durationMs = (int) (s * 1000);
        }
        return durationMs;
    }

    public int mode() {
        return mode;
    }

    // ---------------- 队列构造 ----------------

    /** 用新列表替换队列并从头/指定位置播放 */
    public void playList(List<Item> songs, int startIndex) {
        if (songs == null || songs.isEmpty()) return;
        queue.clear();
        queue.addAll(songs);
        shuffleHistory.clear();
        index = Math.max(0, Math.min(startIndex, queue.size() - 1));
        notifyQueue();
        startCurrent(0);
    }

    /** 插到当前曲目之后（「下一首播放」） */
    public void playNext(List<Item> songs) {
        if (songs == null || songs.isEmpty()) return;
        int at = index < 0 ? queue.size() : index + 1;
        queue.addAll(at, songs);
        notifyQueue();
    }

    public void append(List<Item> songs) {
        if (songs == null || songs.isEmpty()) return;
        queue.addAll(songs);
        notifyQueue();
        if (index < 0) {
            index = 0;
            startCurrent(0);
        }
    }

    public void removeAt(int i) {
        if (i < 0 || i >= queue.size()) return;
        boolean wasCurrent = i == index;
        queue.remove(i);
        if (queue.isEmpty()) {
            index = -1;
            stopInternal();
            notifyQueue();
            notifyTrack();
            return;
        }
        if (i < index) index--;
        else if (wasCurrent) {
            if (index >= queue.size()) index = queue.size() - 1;
            startCurrent(0);
        }
        notifyQueue();
    }

    public void move(int from, int to) {
        if (from < 0 || from >= queue.size() || to < 0 || to >= queue.size() || from == to) return;
        Item it = queue.remove(from);
        queue.add(to, it);
        if (index == from) index = to;
        else if (from < index && to >= index) index--;
        else if (from > index && to <= index) index++;
        notifyQueue();
    }

    public void clearQueue() {
        queue.clear();
        index = -1;
        stopInternal();
        notifyQueue();
        notifyTrack();
    }

    // ---------------- 播放控制 ----------------

    /**
     * 网络切换、且地址**真的**换了（Library 回调，主线程）：正在播/正在缓冲就用新地址断点续播。
     *
     * <p>方案 A 只在当前地址不可用时才换地址，所以走到这里就意味着旧地址已经不通、
     * 手上的流多半也断了 —— 直接用新地址重建，用户听到的是几秒的续播而不是「莫名停止」。
     * 没在播放（暂停/停止）时只更新地址，下次起播自然会用新的。
     */
    private void handleAddressChanged(String url, long latencyMs) {
        Item cur = current();
        if (!playing && !buffering) {
            PlayLog.w(TAG, "地址已切换（未在播放，仅更新地址）" + PlayLog.safeUrl(url));
            return;
        }
        if (cur == null) return;
        int resumeAt = Math.max(0, positionMs);
        PlayLog.w(TAG, "地址已切换 → 断点续播 song=" + cur.id + " pos=" + resumeAt
                + " 延迟=" + latencyMs + "ms url=" + PlayLog.safeUrl(url));
        notifyError("网络已切换，正在用新地址续播…");
        startCurrent(resumeAt);
    }

    /**
     * 确保前台播放服务在跑。
     *
     * <p>通知栏 / 锁屏控制、以及「切到后台不被系统回收」都靠这个服务。以前只有
     * {@code MainActivity.playNow()} 那条路会 {@code startService} —— 从**播放队列页**点歌、
     * 按耳机键切歌、从云端恢复队列后起播，都绕过了它，于是**没有通知栏、退到后台还可能被杀**。
     * 现在收敛到「真正起播」这一个点（startCurrent 是唯一入口），所有播放路径都覆盖。
     */
    private void ensureService() {
        try {
            android.content.Intent i = new android.content.Intent(appCtx, PlaybackService.class);
            // Android 8+ 必须用 startForegroundService；用 startService 在后台会被系统拒绝，
            // 表现就是「切歌/自动续播时莫名其妙不播了」。
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                appCtx.startForegroundService(i);
            } else {
                appCtx.startService(i);
            }
        } catch (Throwable ignored) {
        }
    }

    private void startCurrent(int seekMs) {
        Item cur = current();
        if (cur == null) return;
        main.removeCallbacks(releasePausedStream);
        // 切歌 / 切网重新起播：作废在途建流（否则旧歌的“建流已在途”防抖会拦掉新地址起播），
        // 并取消旧地址的前台写盘下载（保留 .part，新任务用当前地址断点续传）。
        bassGen++;
        bassPendingTrackId = "";
        LocalCacheProxy.DownloadState prevState = activeProgressiveState;
        activeProgressiveState = null;
        if (prevState != null) prevState.cancel();
        playbackEpoch++;
        playbackSongId = cur.id == null ? "" : cur.id;
        // 本地要起播了 → 若正在 DLNA 推送，先把音箱那边停掉并清状态，否则两边同时出声。
        // （这里只负责「收掉推送」，不回调起播，避免和 handBackToPhone 互相递归。）
        com.lixscn.subsonicplayer.core.dlna.DlnaController dc =
                com.lixscn.subsonicplayer.core.dlna.DlnaController.peek();
        if (dc != null && dc.isCasting()) dc.releaseForLocalPlayback();
        ensureService();
        restoreSeekMs = Math.max(0, seekMs);
        pendingProxySeekMs = restoreSeekMs;
        networkInterrupted = false;
        networkResumeMs = 0;
        lastStateSaveAt = 0;
        releasePlayer();
        durationMs = cur.durationSec > 0 ? cur.durationSec * 1000 : 0;
        positionMs = restoreSeekMs;
        scrobbledCurrent = false;
        playWhenReady = true;
        preparing = true;
        buffering = true;
        bassRetryCount = 0;
        bassNetRetry = 0;
        bassLastPos = 0;
        bassFrozenTicks = 0;
        bassEndTicks = 0;
        bassStallTicks = 0;
        notifyTrack();
        notifyProgress();

        String url = isDirect(cur) ? cur.streamUrl : library.streamUrl(cur.id);
        if (url == null || url.length() == 0) {
            preparing = false;
            buffering = false;      // 必须一起清：否则界面永远停在「缓冲中…」（用户以为在加载，其实什么都没发生）
            releaseWake();
            notifyError("无法获取播放地址");
            return;
        }
        // ---- 引擎选择：BASS 优先，MP4/M4A 交给系统解码器（它能用 Range 请求取尾部 moov） ----
        FormatSupport.Engine engine = FormatSupport.engineFor(cur, BassNative.available());
        if (engine == FormatSupport.Engine.BASS) {
            startWithBass(cur, url);
            return;
        }
        if (engine == FormatSupport.Engine.NONE) {
            preparing = false;
            buffering = false;
            notifyError("无法播放：" + FormatSupport.unsupportedReason(cur));
            return;
        }
        PlayLog.init(appCtx);
        PlayLog.i("engine=SYSTEM song=" + cur.id + " title=" + (cur.title == null ? "" : cur.title)
                + " suffix=" + FormatSupport.suffixOf(cur) + " bitrate=" + cur.bitrate
                + " url=" + PlayLog.safeUrl(url));
        try {
            mp = new MediaPlayer();
            // 系统解码器路径也持有 CPU 唤醒锁（BASS 路径由 acquireWake 负责），避免息屏后被休眠拖死。
            try {
                mp.setWakeMode(appCtx, android.os.PowerManager.PARTIAL_WAKE_LOCK);
            } catch (Throwable ignored) {
            }
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mp.setDataSource(url);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer m) {
                    preparing = false;
                    buffering = false;
                    int d = 0;
                    try {
                        d = m.getDuration();
                    } catch (Exception ignored) {
                    }
                    if (d > 0) durationMs = d;
                    if (restoreSeekMs > 0 && restoreSeekMs < durationMs - 1000) {
                        try {
                            m.seekTo(restoreSeekMs);
                        } catch (Exception ignored) {
                        }
                    }
                    applyVolume();
                    Log.i(TAG, "onPrepared dur=" + d + " playWhenReady=" + playWhenReady + " state=" + (mp == null ? "null" : "ok"));
                    if (playWhenReady) {
                        try {
                            // 关键：先拿音频焦点再出声，否则部分 ROM（MIUI）不出声音
                            if (!acquireFocus()) {
                                playing = false;
                                PlayLog.w(TAG, "音频焦点被拒，未开始播放");
                                notifyError("无法获取音频焦点，已暂停（可能有其他应用正在播放）");
                                notifyProgress();
                                return;
                            }
                            m.start();
                            playing = true;
                            acquireWake();
                            main.removeCallbacks(ticker);
                            main.post(ticker);
                            networkInterrupted = false;
                            networkResumeMs = 0;
                            saveState();
                        } catch (Exception e) {
                            PlayLog.w(TAG, "start() 抛异常", e);
                            notifyError("播放失败：" + e.getMessage());
                        }
                    }
                    notifyProgress();
                    // 上报「正在播放」
                    Item cur = current();
                    scrobble(cur, false);
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer m) {
                    onTrackFinished();
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer m, int what, int extra) {
                    preparing = false;
                    playing = false;
                    buffering = false;
                    PlayLog.w(TAG, "MediaPlayer 错误 what=" + what + " extra=" + extra
                            + " song=" + (current() == null ? "?" : current().id));
                    // ① 先判断是不是「系统解码器解不了这个格式」——是就改用 BASS 重试一次。
                    //    这是覆盖所有漏网格式的关键：不依赖码率/后缀的预判，失败即兜底。
                    final Item cur = current();
                    if (cur != null && BassNative.available() && !bassTriedTrackId.equals(cur.id)) {
                        bassTriedTrackId = cur.id;
                        String u = urlFor(cur);
                        if (u != null && u.length() > 0) {
                            PlayLog.w(TAG, "系统解码器失败，改用 BASS 重试 song=" + cur.id
                                    + " suffix=" + FormatSupport.suffixOf(cur)
                                    + " what=" + what + " extra=" + extra);
                            notifyError("系统解码器不支持，正在用 BASS 重试…");
                            startWithBass(cur, u);
                            return true;
                        }
                    }
                    // ② 取流失败先别急着跳过：很可能是当前用的地址（内网/外网）切网后不可达，
                    //    换另一个地址重试一次同一首，成功率高很多。
                    if (cur != null && !cur.id.equals(retriedTrackId)) {
                        retriedTrackId = cur.id;
                        notifyError("取流失败，正在切换网络地址重试…");
                        library.reconnectAlternate(new Library.Done<Boolean>() {
                            @Override
                            public void ok(Boolean switched) {
                                if (switched != null && switched.booleanValue()) {
                                    startCurrent(positionMs);
                                } else {
                                    notifyError("播放出错（格式或网络问题），已跳过");
                                    nextAuto();
                                }
                            }

                            @Override
                            public void fail(String message) {
                                notifyError("播放出错（格式或网络问题），已跳过");
                                nextAuto();
                            }
                        });
                        return true;
                    }
                    notifyError("播放出错（格式可能不受支持），已跳过");
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            nextAuto();
                        }
                    });
                    return true;
                }
            });
            mp.prepareAsync();
        } catch (Exception e) {
            preparing = false;
            playing = false;
            buffering = false;
            PlayLog.w(TAG, "MediaPlayer 创建/配置失败: " + e, e);
            notifyError("无法播放：" + e.getMessage());
        }
    }

    /**
     * 超过此大小就走「本地回环代理边下边播 + 同时写盘」，下载完成切本地文件流。
     *
     * <p>2027-01 真机 1.3.1 日志：阈值 32MB 漏掉了 20–30MB 的 FLAC，它们仍直连 URL，
     * 被 BASS 整首缓存进 Native（29MB FLAC 就出现 Native 100MB+、RSS 290MB）；
     * 而且 MIUI 的 PowerKeeper 会连前台播放服务一起 AutoPowerKill（exit-info）。
     * 降到 8MB 覆盖所有无损曲目；代理阶段改用 BASS_STREAM_BLOCK（Native 只保留有限缓冲），
     * 下载完成后仍切到完整本地文件流，恢复可 seek 与断点续播。
     */
    private static final long LARGE_FILE_BYTES = 8L * 1024 * 1024;
    /** 曲尾预取同样会再占一份完整文件的内存；超过这个大小不建预取流，改为后台下载 */
    private static final long PRELOAD_STREAM_MAX_BYTES = 12L * 1024 * 1024;

    /** 估算文件字节数：优先服务端 size，缺失时用「码率 × 时长」。 */
    private long estimateBytes(Item song) {
        if (song == null) return 0;
        if (song.size > 0) return song.size;
        if (song.bitrate > 0 && song.durationSec > 0) {
            // 声屿返回的 bitRate 已是 bps（如 1646641），标准 Subsonic 返回 kbps（如 320）。
            // 以前一律 ×1000，把 44MB 的 FLAC 估算成 45,147MB（日志可见），导致阈值判断失真。
            long bps = song.bitrate > 100000 ? (long) song.bitrate : (long) song.bitrate * 1000L;
            return bps / 8L * song.durationSec;
        }
        return 0;
    }

    /** 本地回环代理 URL（LocalCacheProxy）——只有这类 URL 使用 BASS_STREAM_BLOCK 建流。 */
    private static boolean isProxyUrl(String url) {
        return url != null && url.startsWith("http://127.0.0.1:");
    }

    /**
     * 用 BASS 播放当前曲目 —— 除 MP4/M4A 外所有格式的常规路径。
     *
     * <p>走这条路的理由：系统解码器解不了 DSD(.dsf)/APE/WavPack/高码率 WAV/FLAC，
     * 而且对一部分文件会「假播放」（prepare 成功、报在播放、就是没声）。
     * BASS 自带这些解码器（见 jniLibs 里的 libbass*.so）。
     *
     * <p>为什么 MP4/M4A 反而**不**走这里：本库的 m4a 多为 moov 在文件末尾（非 faststart），
     * BASS 的 URL 流式解码会直接回 {@code 47 UNSTREAMABLE}；系统 MediaPlayer 能用 HTTP Range
     * 请求取回尾部 moov 再播。分流规则见 {@link FormatSupport#engineFor}，理由见 FormatSupport 类注释。
     */
    private void startWithBass(final Item song, final String url) {
        startWithBass(song, url, true);
    }

    /**
     * @param allowAddressGuard 允许「蜂窝 + 内网地址」时先换地址再建流（换完地址的重入传 false，避免来回递归）
     */
    private void startWithBass(final Item song, final String url, final boolean allowAddressGuard) {
        startWithBass(song, url, allowAddressGuard, false);
    }

    private void startWithBass(final Item song, final String url, final boolean allowAddressGuard,
                               final boolean skipDiskPolicy) {
        // ★ 蜂窝下却拿到内网地址：BASS 只会一路等到 NET_TIMEOUT（15 秒）才报错，
        //   当前曲 + 预取两条流就是 30 秒射频白开（专家在 09-20 日志里抓到过两行 耗时=15xxx ms err=40）。
        //   这里提前换地址，既省电又让起播快十几秒。
        if (allowAddressGuard && url != null && isMeteredNetwork() && isPrivateHost(url)) {
            PlayLog.w(TAG, "蜂窝下拿到内网地址，先换地址再建流 song=" + (song == null ? "?" : song.id));
            notifyError("正在切换网络地址…");
            library.reconnectAlternate(new Library.Done<Boolean>() {
                @Override
                public void ok(Boolean changed) {
                    final String alt = urlFor(song);
                    if (alt != null && alt.length() > 0 && !alt.equals(url)) {
                        PlayLog.w(TAG, "已换地址，重新建流 song=" + song.id + " url=" + PlayLog.safeUrl(alt));
                        startWithBass(song, alt, false);
                    } else {
                        PlayLog.w(TAG, "换地址未成功，仍按原地址建流 song=" + song.id);
                        startWithBass(song, url, false);
                    }
                }

                @Override
                public void fail(String message) {
                    PlayLog.w(TAG, "换地址失败（" + message + "），仍按原地址建流 song=" + song.id);
                    startWithBass(song, url, false);
                }
            });
            return;
        }
        // 拦掉「同一首在建流途中被重复起播」——否则每次都会新起一条流并作废上一条，
        // 界面表现为歌曲被飞快跳过（真机日志：0.5 秒内 8 次）。
        if (buffering && song != null && song.id != null && song.id.equals(bassPendingTrackId)) {
            PlayLog.w(TAG, "建流已在途，忽略重复起播 song=" + song.id + " gen=" + bassGen);
            return;
        }
        // 缓存优先：这首已经在 sp-cache 里（之前边播边存过 / m4a 下载过）→ 直接本地播，**零流量**
        java.io.File hit = cachedFileIfAny(song);
        if (hit != null && hit.exists() && hit.length() > 20000) {
            PlayLog.w(TAG, "命中缓存，本地播放（零流量）" + hit.getName() + " " + (hit.length() / 1024) + " KB");
            main.removeCallbacks(ticker);
            releasePlayer();
            playing = false;
            releaseBassStream();
            bassStallTicks = 0;
            bassCompletionHandled = false;
            bassPendingTrackId = "";
            startWithBassLocal(song, hit.getAbsolutePath());
            return;
        }
        // ★ 大文件不能走 URL 流：BASS 会把整首缓存在 native 内存里（见 LARGE_FILE_BYTES 注释）。
        //   改成「先下到磁盘，再用本地文件建流」——切歌/断网也稳，内存只剩解码缓冲。
        // 声屿音乐：局域网/本机回环直连时由 BASS 自己缓冲并立即起播，不再把整首 FLAC 预下载到本机。
        // 旧的大文件落盘策略只保留给非私网地址（蜂窝/远端慢链路），避免把“打开就播”变成长时间转圈。
        // 原始音质的大文件：统一走「本地回环代理边下边播 + 同时写盘」，给 BASS 的预读有上限，
        // 下载完成后再切本地文件流释放 URL 流缓冲；不区分内外网（局域网也要避免整首占 Native）。
        // 转码音质（maxBitRate/format=mp3）本身数据量小，继续流式即可，不必等整首下完。
        if (!skipDiskPolicy && !isDirect(song) && estimateBytes(song) >= LARGE_FILE_BYTES
                && library.settings().networkQuality() == 0) {
            startProgressiveCachedPlayback(song, url);
            return;
        }
        // 先把预取句柄取出来：这样后面的 releasePlayer() 不会把它一起释放掉
        final long preloaded;
        if (song != null && song.id != null && song.id.equals(bassNextTrackId) && bassNextStream != 0) {
            preloaded = bassNextStream;
            bassNextStream = 0;
        } else {
            preloaded = 0;
        }
        // 关键：先把 MediaPlayer 与旧 ticker 彻底停掉，再开 BASS。
        // 否则在「进度停滞 / 解码失败 → 切 BASS」这条路径上，MediaPlayer 可能仍在出声，
        // 两套引擎同时输出就是用户听到的「重音」。
        main.removeCallbacks(ticker);
        releasePlayer();          // 内部会 releaseBassStream() + mp.release()
        playing = false;
        releaseBassStream();
        bassStallTicks = 0;
        bassCompletionHandled = false;

        // BASS_StreamCreateURL 会同步做 DNS 解析 → TCP → TLS 握手（移动网络下要数秒）。
        // 它原先跑在主线程，真机日志抓到了 ANR：
        //   native: getaddrinfo → BASS_StreamCreateURL → nativeStreamCreateUrl → startWithBass
        // 现在主线程只做状态切换，建流丢到后台线程，完成后回主线程收尾。
        final int gen = ++bassGen;
        bassPendingTrackId = song.id == null ? "" : song.id;
        final String suffix = FormatSupport.suffixOf(song);
        final boolean dsd = "dsf".equals(suffix) || "dff".equals(suffix);
        final boolean blockingUrl = isProxyUrl(url);
        PlayLog.init(appCtx);
        PlayLog.i("engine=BASS gen=" + gen + " song=" + song.id
                + " title=" + (song.title == null ? "" : song.title)
                + " suffix=" + suffix + " dsd=" + dsd
                + " blocking=" + blockingUrl
                + " preloaded=" + (preloaded != 0)
                + " bitrate=" + song.bitrate
                + " url=" + PlayLog.safeUrl(url));
        buffering = true;                    // 等待期间显示「缓冲中…」，而不是界面卡死
        notifyProgress();
        bassExec.execute(new Runnable() {
            @Override
            public void run() {
                long h = preloaded;
                int createErr = 0;
                boolean initFail = false;
                long t0 = android.os.SystemClock.elapsedRealtime();
                try {
                    if (h == 0) {
                        if (!bassInited) {
                            bassInited = BassNative.nativeInit(-1, 44100);
                            if (!bassInited) initFail = true;
                        }
                        if (!initFail) {
                            if (blockingUrl) {
                                // 本地代理流：BASS_STREAM_BLOCK，避免边下边播期间整首文件缓存在 Native 堆。
                                h = dsd ? BassNative.nativeDsdStreamCreateUrlBlocking(url)
                                        : BassNative.nativeStreamCreateUrlBlocking(url);
                            } else {
                                h = dsd ? BassNative.nativeDsdStreamCreateUrl(url)
                                        : BassNative.nativeStreamCreateUrl(url);
                            }
                            // 错误码是「按线程」保存的：必须在建流这个线程里取，回主线程再问已经晚了
                            if (h == 0) createErr = BassNative.nativeErrorCode();
                        }
                    }
                } catch (Throwable t) {
                    createErr = -1;
                }
                PlayLog.i("创建完成 gen=" + gen + " handle=" + h + " err=" + createErr
                        + " initFail=" + initFail
                        + " 耗时=" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms"
                        + " 线程=" + Thread.currentThread().getName());
                final long fh = h;
                final int ferr = createErr;
                final boolean finitFail = initFail;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != bassGen) {
                            PlayLog.w("丢弃过期建流 gen=" + gen + " 当前=" + bassGen + " handle=" + fh);
                            // 建流期间用户已经切歌/停止：丢掉这条流，否则会和新流一起出声
                            if (fh != 0) {
                                try {
                                    BassNative.nativeStop(fh);
                                    BassNative.nativeFreeStream(fh);
                                } catch (Throwable ignored) {
                                }
                            }
                            return;
                        }
                        finishBassStart(song, url, fh, ferr, finitFail, preloaded != 0, blockingUrl);
                    }
                });
            }
        });
    }

    /** 建流完成后回到主线程的收尾（即原 startWithBass 的后半段逻辑） */
    private void finishBassStart(Item song, String url, long h, int createErr, boolean initFail,
                                 boolean usedPreload, boolean blockingUrl) {
        bassPendingTrackId = "";
        currentStreamBlocking = blockingUrl;
        try {
            if (initFail) {
                preparing = false;
                buffering = false;
                notifyError("BASS 初始化失败（错误码 " + BassNative.nativeErrorCode() + "）");
                return;
            }
            bassStream = h;
            if (usedPreload && bassStream != 0) {
                // 预取命中：直接用已经缓冲好的流，省掉建流+起播等待（大文件差别最明显）
                PlayLog.w(TAG, "接管预取流 song=" + song.id + " suffix=" + FormatSupport.suffixOf(song));
            }
            if (bassNextTrackId.equals(song.id)) { bassNextTrackId = ""; }
            if (bassStream == 0) {
                int err = createErr != 0 ? createErr : BassNative.nativeErrorCode();
                PlayLog.w(TAG, "BASS 建流失败 code=" + err + " song=" + song.id);
                // 47=UNSTREAMABLE 41=FILEFORM 44=CODEC：
                // 典型是 MP4/M4A 的 moov 在文件末尾 —— 必须拿到整个文件才能解码，无法流式播放。
                // 这类文件下载到本地就能正常播，所以改成「先整段下载再播」（现在 CDN 4MB/s，2MB 半秒）。
                if (err == 47 || err == 41 || err == 44) {
                    downloadThenPlay(song, urlFor(song));
                    return;
                }
                // ★ 网络类错误（40 超时 / 32 无网络 / 10 SSL / 48 协议 / 49 拒绝）先重试，别急着判死刑。
                // 实测手机到 Cloudflare 这一跳会在 20KB/s ⇄ 450KB/s 之间剧烈波动，
                // 建流赶上低谷就超时；以前直接报「打不开此曲」并停下 —— 用户看到的就是「无故停了不播放」。
                if (isNetworkError(err) && bassNetRetry < 3) {
                    bassNetRetry++;
                    final int attempt = bassNetRetry;
                    PlayLog.w(TAG, "BASS 网络错误 code=" + err + "，第 " + attempt + "/3 次重试 song=" + song.id
                            + (attempt == 1 ? "（先换地址）" : "（同一地址）"));
                    buffering = true;
                    notifyProgress();
                    if (attempt == 1) {
                        // 第 1 次重试**先换地址**：切网后（出门/回家）旧地址多半已经不可达，
                        // 在原地重试 3 次只会白耗二十多秒 —— 用户看到的就是「一出门就播不了」。
                        notifyError("网络异常，正在切换地址重试…");
                        library.reconnectAlternate(new Library.Done<Boolean>() {
                            @Override
                            public void ok(Boolean switched) {
                                if (switched != null && switched.booleanValue()) {
                                    PlayLog.w(TAG, "已换到新地址，重试 song=" + song.id);
                                } else {
                                    PlayLog.w(TAG, "没有可用备选地址，原地重试 song=" + song.id);
                                }
                                retryBassAfterDelay(song, attempt);
                            }

                            @Override
                            public void fail(String message) {
                                retryBassAfterDelay(song, attempt);
                            }
                        });
                    } else {
                        notifyError("网络异常，正在重试（第 " + attempt + "/3 次）…");
                        retryBassAfterDelay(song, attempt);
                    }
                    return;
                }
                // 网络类错误重试 3 次仍失败：再试一次「整段下载后本地播放」——
                // 持续抖动的网络下，流式建不起来但完整 HTTP 下载经常能成。
                if (isNetworkError(err)) {
                    PlayLog.w(TAG, "BASS 网络错误重试 3 次仍未成功，整段下载兜底 song=" + song.id);
                    notifyError("网络不稳，正在整段下载后播放…");
                    downloadThenPlay(song, urlFor(song));
                    return;
                }
                // 只有「文件本身的问题」才自动跳过：
                //   2 = FILEOPEN   服务器上没有这个文件（曲库记录与磁盘不一致）
                //   41 = FILEFORM  格式不支持   44 = CODEC 解码不可用   47 = UNSTREAMABLE 不可流式
                // 网络类错误一律不跳过 —— 跳过会让用户在网络抖动时莫名丢歌。
                if (err == 2 || err == 41 || err == 44 || err == 47) {
                    if (skipBrokenTrack("这首歌在服务器上找不到或无法解码（错误码 " + err + "）")) return;
                }
                preparing = false;
                buffering = false;
                releaseWake();          // 彻底放不了：别一直攥着唤醒锁
                notifyError("BASS 打不开此曲（错误码 " + err + "）：" + FormatSupport.unsupportedReason(song));
                return;
            }
            BassNative.nativeSetVolume(bassStream,
                    Math.max(0f, Math.min(1f, volumePercent / 100f)) * duckFactor);
            // URL 流刚建好时这一次 seek 经常失败（BASS 还没拿到足够数据做「秒 ↔ 字节」换算），
            // 所以只当「尽力而为」，真正的定位交给起播后的 seekAfterStart 重试。
            if (restoreSeekMs > 0 && !currentStreamBlocking) {
                BassNative.nativeSeekSec(bassStream, restoreSeekMs / 1000.0);
            }
            if (currentStreamBlocking && restoreSeekMs > 0) {
                pendingProxySeekMs = restoreSeekMs;      // BLOCK 流不可 seek：切本地文件流后再跳
            }

            preparing = false;
            if (playWhenReady && !acquireFocus()) {
                playing = false;
                buffering = false;
                notifyError("无法获取音频焦点，已暂停（可能有其他应用正在播放）");
                return;
            }
            // ★ 建流是异步的：这期间用户可能已按暂停（playWhenReady=false）。
            //   以前无条件 nativePlay（第二个参数是「是否从头重放」，不是播放/暂停）→ 真的出声，
            //   但 playing=false（不取唤醒锁、不跑心跳）→「暂停了还在放」且这首放完不会自动切歌。
            boolean ok;
            if (playWhenReady) {
                ok = BassNative.nativePlay(bassStream, true);
            } else {
                ok = true;                       // 流建好了但用户已暂停：保持暂停，不要出声
                PlayLog.w(TAG, "建流完成时用户已暂停，保持暂停 song=" + song.id);
            }
            playing = ok && playWhenReady;
            if (playing) acquireWake();
            buffering = false;
            PlayLog.w(TAG, "BASS 播放 song=" + song.id + " suffix=" + FormatSupport.suffixOf(song)
                    + " ok=" + ok + " blocking=" + currentStreamBlocking
                    + " dur=" + BassNative.nativeDurationSec(bassStream));
            if (!playing && playWhenReady) {
                notifyError("BASS 播放失败（错误码 " + BassNative.nativeErrorCode() + "）");
            } else {
                main.removeCallbacks(ticker);
                main.post(ticker);
                scrobble(song, false);
                cacheInBackground(song);   // 边播边存：下次重播零流量（受流量模式约束）
                if (currentStreamBlocking && restoreSeekMs > 0) pendingProxySeekMs = restoreSeekMs;
                if (restoreSeekMs > 0 && !currentStreamBlocking) seekAfterStart(bassStream, restoreSeekMs);
                if (playing) {
                    networkInterrupted = false;
                    networkResumeMs = 0;
                    lastStateSaveAt = android.os.SystemClock.elapsedRealtime();
                    saveState();           // 起播成功立即存档：被杀后能恢复到当前曲目/位置
                }
            }
            notifyProgress();
        } catch (Throwable t) {
            preparing = false;
            buffering = false;
            PlayLog.w(TAG, "BASS 播放异常", t);
            notifyError("BASS 播放异常：" + t.getMessage());
        }
    }

    /**
     * 起播后再补一次「断点续播」定位（URL 流专用）。
     *
     * <p>为什么需要：{@code BASS_ChannelSetPosition} 在 URL 流刚建好时经常返回 false
     * ——BASS 还没缓冲到足够的数据做「秒 ↔ 字节」换算。真机实测切网续播会因此**从 0 开始**，
     * 用户听到的是「歌从头放了」。这里在起播后按 0.6s、1.2s… 退避重试几次，到位就停。
     */
    private void seekAfterStart(final long handle, final int targetMs) {
        final int[] tries = {0};
        Runnable r = new Runnable() {
            @Override
            public void run() {
                if (handle == 0 || bassStream != handle) return;      // 已经切歌/停止
                if (tries[0] > 0) {
                    long nowMs = Math.round(BassNative.nativePositionSec(handle) * 1000);
                    if (nowMs >= targetMs - 4000) return;             // 已经到位，不再打扰
                }
                boolean ok = BassNative.nativeSeekSec(handle, targetMs / 1000.0);
                tries[0]++;
                PlayLog.w(TAG, "续播定位第 " + tries[0] + " 次 target=" + targetMs + "ms ok=" + ok
                        + " pos=" + Math.round(BassNative.nativePositionSec(handle) * 1000) + "ms");
                if (tries[0] < 6) main.postDelayed(this, 600L * tries[0]);
            }
        };
        main.postDelayed(r, 300);
    }

    /**
     * 推测「下一首」（不改动播放状态）。
     * 随机模式无法预知，就不预取；单曲循环要重播本首，也无需另取。
     */
    private Item peekNext() {
        if (queue.size() < 2 || index < 0 || index >= queue.size()) return null;
        if (mode == MODE_SHUFFLE) return null;
        if (mode == MODE_REPEAT_ONE) return queue.get(index);
        int ni = index + 1;
        if (ni >= queue.size()) {
            if (mode != MODE_REPEAT_ALL) return null;
            ni = 0;
        }
        return queue.get(ni);
    }

    /**
     * 提前把下一首的 BASS 流建好（BASS 会立刻在后台下载缓冲），切歌时直接接管。
     * 只在临近曲尾（40 秒内）才开始，避免长时间两条流同时占带宽。
     *
     * <p>现在全曲库都走 BASS，所以每首歌临近结尾都会预取 —— 而
     * {@code BASS_StreamCreateURL} 是**同步阻塞**的（DNS→TCP→TLS，移动网要数秒），
     * 放主线程就是 ANR（真机已抓到过）。因此建流同样丢到 {@link #bassExec}，
     * 主线程只负责发起与收留结果。
     */
    private void preloadNext() {
        if (!BassNative.available()) return;
        if (!mayUseDataForPrefetch()) return;   // 省流模式下蜂窝网不做任何预取
        Item cur = current();
        final Item next = peekNext();
        if (next == null || cur == null || next.id.equals(cur.id)) return;
        if (isDirect(cur) || isDirect(next)) return;   // 电台直播流不预取下一首
        // 刚刚预取失败过（同一首、1 分钟内）就别再试：心跳每拍都会调到这里，
        // 没有这行就会在曲尾 15 秒里反复砸网络（每次 DNS+TCP+TLS），白耗射频。
        if (next.id.equals(prefetchFailedTrackId)
                && android.os.SystemClock.elapsedRealtime() - prefetchFailedAt < 60000) return;
        // MP4/M4A 流式放不了（moov 在尾部）：预取改成「提前把整首下好」。
        // 它比建流慢得多（整首 vs 几秒缓冲），所以要早开始 —— 只等当前曲目起播 5 秒就让带宽。
        if (FormatSupport.isMp4Family(FormatSupport.suffixOf(next))) {
            // m4a 的预取是「整首下载」，很费流量：开始太早，一旦用户切歌就整首都白下了。
            // 实测 3.7MB 约 13 秒下完，所以留最后 2 分钟开始就够，别一开播就下。
            if (durationMs <= 0 || positionMs < durationMs - 120000) return;
            prefetchMp4(next);
            return;
        }
        if (bassNextStream != 0 || bassPreloading) return;
        // 流式预取只在曲尾 15 秒内开始（原先 40 秒）：越早开始，切歌/停止时浪费的流量越多
        if (durationMs <= 0 || positionMs < durationMs - 15000) return;
        if (FormatSupport.engineFor(next, true) != FormatSupport.Engine.BASS) return;
        // ★ 大文件的 BASS 预取流会**再占一份完整文件的内存**（当前一首 + 预取一首 = 双倍），
        //   120MB 的 WAV 就是 240MB —— 改成后台下载到磁盘，切歌时命中缓存本地秒开。
        long nextBytes = estimateBytes(next);
        if (nextBytes >= PRELOAD_STREAM_MAX_BYTES) {
            PlayLog.i("大文件预取改为下载 song=" + next.id + " 约" + (nextBytes / 1024 / 1024) + "MB");
            prefetchMp4(next);
            return;
        }
        final String url = library.streamUrl(next.id);
        if (url == null || url.length() == 0) return;
        final String suffix = FormatSupport.suffixOf(next);
        final boolean dsd = "dsf".equals(suffix) || "dff".equals(suffix);
        final int pgen = ++preloadGen;
        bassPreloading = true;
        PlayLog.i("预取发起 song=" + next.id + " suffix=" + suffix + " dsd=" + dsd);
        preloadExec.execute(new Runnable() {
            @Override
            public void run() {
                long h = 0;
                int err = 0;
                long t0 = android.os.SystemClock.elapsedRealtime();
                try {
                    h = dsd ? BassNative.nativeDsdStreamCreateUrl(url)
                            : BassNative.nativeStreamCreateUrl(url);
                    if (h == 0) err = BassNative.nativeErrorCode();   // 错误码按线程保存，必须在这条线程取
                } catch (Throwable t) {
                    err = -1;
                }
                final long fh = h;
                final int ferr = err;
                final long cost = android.os.SystemClock.elapsedRealtime() - t0;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        bassPreloading = false;
                        if (fh == 0) {
                            // 预取失败不影响当前播放：切歌时现建流就行，只是慢一点。
                            // ★ 但必须记住这次失败：心跳每拍都会调 preloadNext，
                            //   没有记忆就会在曲尾 15 秒里重试几十次（每次 DNS+TCP+TLS，白耗射频）。
                            PlayLog.i("预取失败 song=" + next.id + " err=" + ferr + " 耗时=" + cost + "ms");
                            prefetchFailedTrackId = next.id;
                            prefetchFailedAt = android.os.SystemClock.elapsedRealtime();
                            return;
                        }
                        if (pgen != preloadGen || bassNextStream != 0) {
                            PlayLog.w("丢弃过期预取 song=" + next.id + " handle=" + fh);
                            try {
                                BassNative.nativeStop(fh);
                                BassNative.nativeFreeStream(fh);
                            } catch (Throwable ignored) {
                            }
                            return;
                        }
                        bassNextStream = fh;
                        bassNextTrackId = next.id;
                        PlayLog.i("预取完成 song=" + next.id + " handle=" + fh + " 耗时=" + cost + "ms");
                    }
                });
            }
        });
    }

    /** 释放预取流（没被接管时） */
    private void releaseBassNext() {
        preloadGen++;          // 让还在后台建的预取流作废
        bassPreloading = false;
        if (bassNextStream != 0) {
            try {
                BassNative.nativeStop(bassNextStream);
                BassNative.nativeFreeStream(bassNextStream);
            } catch (Throwable ignored) {
            }
            bassNextStream = 0;
            bassNextTrackId = "";
        }
    }

    /** 只查缓存文件在不在（不做容量裁剪，可以放心在主线程调用） */
    private java.io.File cachedFileIfAny(Item song) {
        if (song == null || song.id == null) return null;
        if (isDirect(song)) return null;        // 电台直播流不落缓存
        try {
            java.io.File dir = com.lixscn.subsonicplayer.core.MediaCache.dir(appCtx);
            String ext = FormatSupport.suffixOf(song);
            if (ext.length() == 0) ext = "bin";
            java.io.File f = new java.io.File(dir, song.id + "." + ext);
            if (f.isFile()) return f;
            // 后缀是从 contentType 兜底出来的、或以前服务端没给后缀时，老缓存的文件名是 <id>.bin。
            // 名字对不上就当「没缓存」会白丢已经下好的数据（还会重新走一遍网络），所以回退查一次。
            if (!"bin".equals(ext)) {
                java.io.File legacy = new java.io.File(dir, song.id + ".bin");
                if (legacy.isFile()) return legacy;
            }
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 这首是否已有**完整的本地缓存**（{@code sp-cache} 里的整首文件）。
     *
     * <p>给界面画「本地」标志用：只做一次 stat，主线程可以调。
     * 正在下载（只有 .part）不算 —— 那时还没法离线播。
     */
    public boolean isCachedLocally(Item song) {
        java.io.File f = cachedFileIfAny(song);
        return f != null && f.isFile() && f.length() > 20000;
    }

    /** 当前活动网络是否计费（蜂窝 / 热点）。判断不出来时按「计费」处理 —— 省流量优先。 */
    private boolean isMeteredNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm == null || cm.isActiveNetworkMetered();
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 当前是否允许「预取 / 缓存」。受设置里的流量模式约束：
     * {@code 0}=省流（蜂窝不做，默认） {@code 1}=标准（都做） {@code 2}=关闭（都不做）。
     */
    private boolean mayUseDataForPrefetch() {
        int m = library.settings().dataMode();
        if (m == 2) return false;
        if (m == 0) return !isMeteredNetwork();
        return true;
    }

    /** URL 是不是指向局域网地址（蜂窝下必然连不通，别再试） */
    static boolean isPrivateHost(String url) {
        if (url == null) return false;
        try {
            String host = new java.net.URL(url).getHost();
            if (host == null) return false;
            if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("127.")) return true;
            if (host.startsWith("100.")) {
                int second = Integer.parseInt(host.split("\\.")[1]);
                return second >= 64 && second <= 127;   // Tailscale/CGNAT 内网直连
            }
            if (host.startsWith("172.")) {
                int second = Integer.parseInt(host.split("\\.")[1]);
                return second >= 16 && second <= 31;
            }
            return host.endsWith(".local");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 「边播边存」：正在流式播放的曲子，后台整首存进 {@code sp-cache}，下次重播**零流量**。
     *
     * <p>代价是首次会多下一遍（用户已确认接受），所以只在 {@link #mayUseDataForPrefetch()} 允许时做
     * —— 默认「省流」模式即**只在 WiFi 下**才缓存，蜂窝永远不额外花流量。
     */
    /**
     * 正在后台缓存的曲目进度（0-100）；{@code -1} 表示这首没有在缓存。给播放页进度条画「已缓存」用。
     */
    public int cachePercent(String songId) {
        if (songId == null || !songId.equals(cacheSongId)) return -1;
        if (cacheTotal <= 0) return 0;
        int p = (int) (cacheDownloaded * 100L / cacheTotal);
        return Math.max(0, Math.min(100, p));
    }

    /** 下载结束/失败后清掉进度（避免浮层停在 100% 或旧数据） */
    private void clearDownloadProgress(String songId) {
        if (songId != null && songId.equals(cacheSongId)) {
            cacheSongId = "";
            cacheDownloaded = 0;
            cacheTotal = 0;
            cacheBps = 0;
        }
    }

    /** 前台下载结束后清掉「让位」标记（只清自己那一首，别误清新任务的） */
    private void clearForegroundDownload(String songId) {
        if (songId != null && songId.equals(foregroundDownloadId)) foregroundDownloadId = "";
    }

    /** 当前下载速度（字节/秒）；0 = 没在下载 */
    public int cacheBps() {
        return cacheBps;
    }

    /** 下载剩余秒数；-1 = 无法估算 */
    public int downloadEtaSec() {
        if (cacheTotal <= 0 || cacheBps <= 0) return -1;
        long remain = Math.max(0, (long) cacheTotal - cacheDownloaded);
        return (int) (remain / cacheBps);
    }

    /**
     * 把**整个播放队列**缓存到本地（专家说的唯一真正的省电杠杆）。
     *
     * <p>命中缓存的曲目在蜂窝上播放时几乎不开射频：一次 44 分钟车程的蜂窝耗电可从
     * 203mAh 降到 5~15mAh。代价是首次在 WiFi 下多下一遍（用户已接受这个功能）。
     *
     * <p>约束：只在 {@link #mayUseDataForPrefetch()} 允许时做（默认「省流」= 仅 WiFi）；
     * 串行下载，中断/切到蜂窝会立刻停；每首下完打一行日志，界面上能看进度。
     */
    public void cacheWholeQueue() {
        if (!mayUseDataForPrefetch()) {
            notifyError("当前流量模式不允许缓存（连上 WiFi，或到设置里改流量模式）");
            return;
        }
        final java.util.List<Item> snapshot = new ArrayList<Item>(queue);
        if (snapshot.isEmpty()) {
            notifyError("队列是空的");
            return;
        }
        notifyError("开始缓存整个队列（" + snapshot.size() + " 首），可以继续听歌");
        new Thread(new Runnable() {
            @Override
            public void run() {
                int done = 0, skipped = 0, failed = 0;
                for (Item it : snapshot) {
                    if (it == null || it.id == null) continue;
                    if (isDirect(it)) continue;      // 电台直播流不缓存
                    if (!mayUseDataForPrefetch()) {
                        PlayLog.w(TAG, "整队缓存中止：网络已切到计费网络（已下 " + done + " 首）");
                        break;
                    }
                    java.io.File hit = cachedFileIfAny(it);
                    if (hit != null && hit.exists() && hit.length() > 20000) { skipped++; continue; }
                    final String url = library.streamUrl(it.id);
                    if (url == null || url.length() == 0) { failed++; continue; }
                    java.io.File out = cacheFileFor(it);
                    if (out == null) { failed++; continue; }
                    PlayLog.i("整队缓存 " + (done + skipped + failed + 1) + "/" + snapshot.size()
                            + " song=" + it.id + " " + it.title);
                    if (downloadToFile(url, out, "整队缓存", it)) done++;
                    else failed++;
                }
                final int d = done, s = skipped, fa = failed;
                PlayLog.i("整队缓存结束：新下 " + d + " 首，已有 " + s + " 首，失败 " + fa + " 首");
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        notifyError("整队缓存结束：新下 " + d + " 首" + (s > 0 ? "，已有 " + s + " 首" : "")
                                + (fa > 0 ? "，失败 " + fa + " 首" : ""));
                    }
                });
            }
        }, "cache-queue").start();
    }
    private void cacheInBackground(final Item song) {
        if (song == null || song.id == null) return;
        if (isDirect(song)) return;                                  // 电台直播流不缓存
        if (!mayUseDataForPrefetch()) return;
        if (song.id.equals(prefetchingTrackId)) return;              // 已经在下载 / 已经下过
        java.io.File probe = cachedFileIfAny(song);
        if (probe != null && probe.exists() && probe.length() > 20000) return;   // 已缓存
        final String url = library.streamUrl(song.id);
        if (url == null || url.length() == 0) return;
        // 声屿/局域网直连以立即流式播放优先，不在播放同时悄悄再下载一遍；
        // 用户仍可在菜单显式“下载到本机/缓存整队”，那是明确操作而不是自动行为。
        // 仅声屿直连关闭播放同时自动再下载一遍；其他服务的原有边播边存策略保留。
        if (library.isXingyu()) return;
        // 蜂窝下却拿到内网地址（网络刚切、地址还没更新）→ 直接放弃：
        // 连不通只会白等 8 秒 ×2 次重试，白白开射频、白耗电
        // （2026-09-18 的日志里就有一串 `failed to connect to /192.168.0.220 … from /10.10.14.170`）
        if (isMeteredNetwork() && isPrivateHost(url)) {
            PlayLog.w(TAG, "边播边存跳过（蜂窝下拿到内网地址，连不通）song=" + song.id);
            return;
        }
        prefetchingTrackId = song.id;
        cacheSongId = song.id;          // 进度条据此显示「正在缓存这首」的进度
        cacheDownloaded = 0;
        cacheTotal = 0;
        final int epoch = playbackEpoch;
        PlayLog.i("边播边存发起 song=" + song.id);
        new Thread(new Runnable() {
            @Override
            public void run() {
                java.io.File out = cacheFileFor(song);               // 含容量裁剪，放后台线程做
                if (out == null || (out.exists() && out.length() > 20000)) return;
                downloadToFile(url, out, "边播边存", song, epoch);
            }
        }).start();
    }

    /** 曲目在下载缓存里的目标文件（顺带做一次容量裁剪，避免越下越多吃掉用户存储） */
    private java.io.File cacheFileFor(Item song) {
        if (song == null || song.id == null) return null;
        try {
            com.lixscn.subsonicplayer.core.MediaCache.prune(appCtx,
                    com.lixscn.subsonicplayer.core.MediaCache.MAX_BYTES);
            java.io.File dir = com.lixscn.subsonicplayer.core.MediaCache.dir(appCtx);
            String ext = FormatSupport.suffixOf(song);
            if (ext.length() == 0) ext = "bin";
            return new java.io.File(dir, song.id + "." + ext);
        } catch (Throwable t) {
            PlayLog.w(TAG, "缓存目录不可用", t);
            return null;
        }
    }

    /**
     * BASS 网络错误后的延迟重试（「先换地址」与「原地重试」共用）。
     *
     * <p>URL 在这里才现取：等待期间地址可能已经被换成内网/外网另一个，
     * 直接用 captured 的旧 URL 重试等于白换。
     */
    private void retryBassAfterDelay(final Item song, final int attempt) {
        long delay = attempt <= 1 ? 2500L : (attempt == 2 ? 6000L : 12000L);
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                Item c = current();
                if (c == null || song.id == null || !song.id.equals(c.id)) return;
                // 期间网络恢复回调 / 用户手动继续已重新起播：不要重复建流。
                if (playing || networkInterrupted) return;
                startWithBass(song, urlFor(song));
            }
        }, delay);
    }

    /**
     * BASS 错误码里属于「这一跳暂时不通」的：值得稍后重试，而不是判定这首放不了。
     * 40=TIMEOUT 32=NONET 10=SSL 48=PROTOCOL 49=DENIED。
     */
    private static boolean isNetworkError(int err) {
        return err == 40 || err == 32 || err == 10 || err == 48 || err == 49;
    }

    /**
     * 把 url 整段下到 out（先写 .part 再改名）。可在任意线程调用。
     *
     * <p>为什么不用 MediaPlayer 的流式方案：mp4 家族要取尾部 moov，它会反复发 Range 请求，
     * 每次连接跨境要 0.5~11 秒；一条顺序连接直接下完整首反而快得多。
     *
     * <p>失败会整个重来一次：链路是抖的（实测 20KB/s ⇄ 450KB/s），重试往往就成了。
     * 重试前会**按曲目重新解析一次地址**：切网换地址后旧地址（多半是内网）已经不通，
     * 拿旧 URL 再撞一次 8 秒超时纯属浪费（真机日志里满屏这种「边播边存下载失败」）。
     *
     * @return 是否成功（文件 > 20KB 才算成功）
     */
    /** 下载入口：同一目标文件串行化，避免前台点播与后台预取同时写一份 .part */
    private boolean downloadToFile(String url, java.io.File out, String tag, Item song) {
        return downloadToFile(url, out, tag, song, -1, null);
    }

    /**
     * @param epoch 后台任务发起时的 {@link #playbackEpoch}；&lt;0 表示不受切歌影响的显式任务
     *              （前台下载自己会查切歌，「整队缓存」是用户明确要求的整队任务）。
     */
    private boolean downloadToFile(String url, java.io.File out, String tag, Item song, int epoch) {
        return downloadToFile(url, out, tag, song, epoch, null);
    }

    private boolean downloadToFile(String url, java.io.File out, String tag, Item song, int epoch,
                                   LocalCacheProxy.DownloadState state) {
        synchronized (downloadLockFor(out.getAbsolutePath())) {
            if (out.exists() && out.length() > 20000) {
                if (state != null) state.setTotal(out.length());
                return true;   // 等锁期间已下完
            }
            return downloadToFileInner(url, out, tag, song, epoch, state);
        }
    }

    /** 后台下载是否已过期：这次起播被换掉了，且当前起播的不是同一首（同一首重新起播可以继续）。 */
    private boolean backgroundDownloadStale(int epoch, Item song) {
        if (epoch < 0 || epoch == playbackEpoch) return false;
        String id = song == null ? null : song.id;
        return id == null || !id.equals(playbackSongId);
    }

    /** 只清自己的在途标记，别把新任务的标记误清掉（多个旧后台线程可能先后收尾）。 */
    private void clearPrefetching(Item song) {
        if (song != null && song.id != null && song.id.equals(prefetchingTrackId)) {
            prefetchingTrackId = "";
        }
    }

    private boolean downloadToFileInner(String url, java.io.File out, String tag, Item song, int epoch,
                                        LocalCacheProxy.DownloadState state) {
        if (backgroundDownloadStale(epoch, song)) {
            PlayLog.i(tag + "跳过过期后台下载 song=" + (song == null ? "?" : song.id));
            clearPrefetching(song);
            return false;
        }
        String useUrl = url;
        for (int attempt = 1; attempt <= 2; attempt++) {
            if (attempt > 1 && song != null && song.id != null) {
                String fresh = library.streamUrl(song.id);
                if (fresh != null && fresh.length() > 0 && !fresh.equals(useUrl)) {
                    PlayLog.w(TAG, tag + "重试改用新地址 " + PlayLog.safeUrl(fresh));
                    useUrl = fresh;
                }
            }
            long total = 0;
            // 稳定 .part：断点续传靠它累计已下字节（并发由 downloadToFile 的锁保证）
            java.io.File tmp = new java.io.File(out.getAbsolutePath() + ".part");
            // 校验信息（ETag/Last-Modified）：文件被服务器换过时 If-Range 会让服务端回 200，
            // 我们据此从头下载，绝不会把旧文件的前半段和新文件拼在一起。
            java.io.File meta = new java.io.File(out.getAbsolutePath() + ".part.meta");
            java.io.FileOutputStream fos = null;
            java.io.InputStream in = null;
            try {
                long offset = tmp.exists() ? tmp.length() : 0;
                String validator = readSmallText(meta);
                if (offset > 0 && (validator == null || validator.length() == 0)) {
                    // 没有校验信息不敢续传（可能拼到已变化的文件上）
                    PlayLog.w(TAG, tag + "缺少断点校验信息，丢弃半截文件重下");
                    tmp.delete();
                    offset = 0;
                }
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(useUrl).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                if (offset > 0) {
                    c.setRequestProperty("Range", "bytes=" + offset + "-");
                    c.setRequestProperty("If-Range", validator);
                }
                int code = c.getResponseCode();
                if (code == 416) {
                    // 半截文件比服务端还长（服务器文件被换过）：丢掉重下
                    PlayLog.w(TAG, tag + "断点无效（416），丢弃半截文件重下");
                    tmp.delete();
                    continue;
                }
                boolean resumed = (code == 206 && offset > 0);
                if (offset > 0 && !resumed) {
                    PlayLog.w(TAG, tag + "服务器未返回 206，从头下载");
                    offset = 0;
                }
                if (!resumed) {
                    // 记录这次响应的校验值，供下次断点续传时 If-Range 使用
                    String v = c.getHeaderField("ETag");
                    if (v == null || v.length() == 0) v = c.getHeaderField("Last-Modified");
                    writeSmallText(meta, v == null ? "" : v);
                }
                long totalBytes;
                if (resumed) {
                    totalBytes = parseTotalFromContentRange(c.getHeaderField("Content-Range"));
                    if (totalBytes <= 0) {
                        int cl = c.getContentLength();
                        if (cl > 0) totalBytes = offset + cl;
                    }
                } else {
                    totalBytes = c.getContentLength();
                }
                total = offset;
                if (totalBytes > 0) {
                    if (state != null) state.setTotal(totalBytes);
                    cacheTotal = (int) Math.min((long) Integer.MAX_VALUE, totalBytes);
                    cacheDownloaded = (int) Math.min(total, Integer.MAX_VALUE);
                }
                if (resumed) PlayLog.i(tag + "断点续传：从 " + (offset / 1024) + " KB 继续");
                in = c.getInputStream();
                fos = new java.io.FileOutputStream(tmp, resumed);
                byte[] buf = new byte[32768];
                int n;
                long t0 = android.os.SystemClock.elapsedRealtime();
                // 后台下载（预取/边播边存）限速：实测不限速时均速只有 114KB/s 却仍在和播放抢带宽，
                // 会把正在播放的流饿死 → 卡顿。前台下载（用户正等着听）不限速。
                // 限速的目的只是「别和播放抢带宽」，不是「省流量」——射频耗电按**开机时间**算，
        // 所以慢速下载等于把射频窗口拉长（专家实测：80KB/s 时下载窗口 ≈ 播放时长）。160KB/s 为折中。
        final boolean foreground = "前台".equals(tag);
        final long maxBps = foreground ? 0L : 160L * 1024;
                boolean aborted = false;
                boolean abortedBySkip = false;
                boolean trackChanged = false;
                int tick = 0;
                long lastNotify = 0;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    total += n;
                    cacheDownloaded = (int) Math.min(total, Integer.MAX_VALUE);   // 进度条实时值
                    // 用户切到别的歌了：旧歌的「边播边存 / 预下载」立刻停，保留 .part 供以后续传。
                    // 否则连跳几首会叠出 N 个后台下载线程，白耗流量电量，还把当前流挤卡。
                    if (backgroundDownloadStale(epoch, song)) {
                        aborted = true;
                        abortedBySkip = true;
                        break;
                    }
                    // 后台任务发现「用户正在前台等这首」→ 让位（保留 .part 给前台续传）
                    if (!foreground && song != null && song.id.equals(foregroundDownloadId)) {
                        PlayLog.i(tag + "让位给前台下载 song=" + song.id
                                + "，已下 " + (total / 1024) + " KB");
                        aborted = true;
                        break;
                    }
                    // 前台下载（用户正等着听）：每 400ms 推一次进度，并把速度算给浮层
                    if (foreground) {
                        long nowN = android.os.SystemClock.elapsedRealtime();
                        if (nowN - lastNotify >= 400) {
                            lastNotify = nowN;
                            cacheBps = (int) (total * 1000L / Math.max(1, nowN - t0));
                            notifyProgress();
                            // ★ 慢速网络下一首 200MB 的歌可能要下几分钟：用户切歌后必须立刻停，
                            //   否则会继续抢带宽/流量，下一首反而卡。
                            Item curNow = current();
                            if (song != null && (curNow == null || !song.id.equals(curNow.id))) {
                                trackChanged = true;
                                break;
                            }
                            if (state != null && state.isCancelled()) {
                                aborted = true;
                                break;
                            }
                        }
                    }
                    // 省流模式：下载途中切到蜂窝（WiFi 出门/断开）不该继续把整首下完 ——
                    // 用户设置「省流（仅 WiFi）」就是这个意思，不查的话一出门就偷偷吃掉几十 MB。
                    // 每 ~1MB 查一次（计费判定要走 ConnectivityManager，别每 32KB 都问）。
                    if (maxBps > 0 && ++tick >= 32) {
                        tick = 0;
                        if (!mayUseDataForPrefetch()) {
                            aborted = true;
                            break;
                        }
                    }
                    if (maxBps > 0) {
                        long el = android.os.SystemClock.elapsedRealtime() - t0;
                        long want = total * 1000L / maxBps;      // 按这个速度本该用掉的时间
                        if (want > el) {
                            try {
                                Thread.sleep(Math.min(300L, want - el));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                }
                fos.flush();
                fos.close();
                fos = null;
                in.close();
                in = null;
                if (trackChanged) {
                    PlayLog.w(TAG, "前台下载中止：用户已切歌 song=" + (song == null ? "?" : song.id)
                            + "，已下 " + (total / 1024) + " KB（保留断点）");
                    return false;
                }
                if (aborted) {
                    PlayLog.w(TAG, tag + "下载中止"
                            + (abortedBySkip ? "（用户已切歌）song=" + (song == null ? "?" : song.id) : "")
                            + "，已下 " + (total / 1024) + " KB（保留断点）");
                    if (!foreground) clearPrefetching(song);   // 只清自己的在途标记
                    return false;
                }
                long ms = Math.max(1, android.os.SystemClock.elapsedRealtime() - t0);
                if (total > 20000) {
                    if (out.exists()) out.delete();
                    if (tmp.renameTo(out)) {
                        meta.delete();   // 下完了，断点信息作废
                        PlayLog.i(tag + "下载完成 " + out.getName() + " " + (total / 1024) + " KB 耗时="
                                + ms + "ms 均速=" + (total / ms) + " KB/s");
                        return true;
                    }
                }
                PlayLog.w(TAG, tag + "下载不完整，只有 " + total + " B（第 " + attempt + " 次）");
            } catch (Throwable e) {
                PlayLog.w(TAG, tag + "下载失败（第 " + attempt + " 次）", e);
            } finally {
                // 半截文件保留：下次重试/重播可续传（容量由 MediaCache.prune 按 LRU 回收）
                if (fos != null) {
                    try {
                        fos.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        // ★ 重试用尽仍失败：清掉在途标记，否则这首以后既不再预取也不再「边播边存」
        //   （用户以为在缓存，其实早就静默停了；专家在代码里挖出来的）
        clearPrefetching(song);
        return false;
    }

    /** 同一目标文件的下载锁：前台点播与后台预取撞到同一首时不要各写一份 .part */
    private static final java.util.HashMap<String, Object> downloadLocks =
            new java.util.HashMap<String, Object>();

    private static Object downloadLockFor(String path) {
        synchronized (downloadLocks) {
            Object lock = downloadLocks.get(path);
            if (lock == null) {
                lock = new Object();
                downloadLocks.put(path, lock);
            }
            return lock;
        }
    }

    /** 解析 {@code Content-Range: bytes 100-499/500} 里的总长度；失败返回 -1 */
    private static long parseTotalFromContentRange(String v) {
        if (v == null) return -1;
        int slash = v.lastIndexOf('/');
        if (slash < 0 || slash + 1 >= v.length()) return -1;
        try {
            return Long.parseLong(v.substring(slash + 1).trim());
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** 读断点校验值（ETag/Last-Modified），文件不存在/过大返回 null */
    private static String readSmallText(java.io.File f) {
        if (f == null || !f.isFile() || f.length() <= 0 || f.length() > 4096) return null;
        java.io.FileInputStream fin = null;
        try {
            fin = new java.io.FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int r = fin.read(b, off, b.length - off);
                if (r <= 0) break;
                off += r;
            }
            return new String(b, 0, off, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return null;
        } finally {
            if (fin != null) {
                try {
                    fin.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void writeSmallText(java.io.File f, String text) {
        java.io.FileOutputStream out = null;
        try {
            out = new java.io.FileOutputStream(f, false);
            out.write((text == null ? "" : text)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 后台把下一首（MP4/M4A 这类流式放不了的）整段下好。
     *
     * <p>动机：这类文件只能「先下载后播」，首次播放要等整首下完（手机上 3MB 约 38 秒）。
     * 与其等切歌时让用户干等，不如现在就下 —— 切歌时 {@link #downloadThenPlay} 命中缓存瞬开。
     * 失败不重试（记在 {@link #prefetchingTrackId} 里），免得每 500ms 的 ticker 反复发线程；
     * 真要放的时候前台下载还会再兜一次。
     */
    private void prefetchMp4(final Item song) {
        if (song == null || song.id == null) return;
        if (isDirect(song)) return;
        if (song.id.equals(prefetchingTrackId)) return;        // 已经下过/正在下
        final java.io.File out = cacheFileFor(song);
        if (out == null) return;
        if (out.exists() && out.length() > 20000) return;      // 已缓存
        final String url = library.streamUrl(song.id);
        if (url == null || url.length() == 0) return;
        prefetchingTrackId = song.id;
        final int epoch = playbackEpoch;
        PlayLog.i("预下载发起 song=" + song.id + " suffix=" + FormatSupport.suffixOf(song));
        // ★ 用 try/finally 清标记：以前失败后 prefetchingTrackId 一直留着，
        //   等于「这首这辈子都不再预取/缓存」，用户以为在缓存其实早停了。
        new Thread(new Runnable() {
            @Override
            public void run() {
                downloadToFile(url, out, "预", song, epoch);
            }
        }).start();
    }

    /**
     * 移动网络下大文件播放前确认。
     *
     * @return true = 已弹出确认框（用户点继续/取消后再动播放）；false = 没有可用界面
     */
    private boolean requestMeteredConfirm(final Item song, final String url, long bytes) {
        if (song.id.equals(meteredPendingTrackId)) return true;   // 已经在等用户操作
        UiCallback cb = uiCallback;
        if (cb == null) return false;
        meteredPendingTrackId = song.id;
        preparing = false;
        buffering = false;
        notifyProgress();
        PlayLog.w(TAG, "移动网络大文件等待确认 song=" + song.id
                + " 约" + (bytes / 1024 / 1024) + "MB");
        try {
            boolean shown = cb.confirmMeteredDownload(song, bytes, new Runnable() {
                @Override
                public void run() {
                    meteredPendingTrackId = "";
                    meteredConfirmedTrackId = song.id;
                    PlayLog.w(TAG, "用户确认移动网络下载 song=" + song.id);
                    startWithBass(song, url, false);
                }
            }, new Runnable() {
                @Override
                public void run() {
                    meteredPendingTrackId = "";
                    PlayLog.w(TAG, "用户取消移动网络下载 song=" + song.id);
                    notifyError("已取消：移动网络下未下载这首歌");
                }
            });
            if (!shown) meteredPendingTrackId = "";
            return shown;
        } catch (Throwable t) {
            meteredPendingTrackId = "";
            PlayLog.w(TAG, "弹移动网络确认框失败", t);
            return false;
        }
    }

    /**
     * 外网原始音质大文件：本地回环代理边下边播 + 同时写入 sp-cache。
     * 上游只请求一次；下载完成后切到本地文件流，释放 BASS 的整首 URL 内存缓冲。
     */
    private void startProgressiveCachedPlayback(final Item song, final String sourceUrl) {
        final java.io.File out = cacheFileFor(song);
        if (out == null) {
            PlayLog.w(TAG, "边下边播：缓存目录不可用 song=" + song.id);
            notifyError("无法准备缓存：缓存目录不可用");
            return;
        }
        final java.io.File part = new java.io.File(out.getAbsolutePath() + ".part");
        final LocalCacheProxy.DownloadState state = new LocalCacheProxy.DownloadState();
        LocalCacheProxy.DownloadState prevState = activeProgressiveState;
        activeProgressiveState = state;
        if (prevState != null && prevState != state) prevState.cancel();
        long bytesPerSec = 0;
        if (song.bitrate > 100000) bytesPerSec = song.bitrate / 8L;          // 声屿返回 bps
        else if (song.bitrate > 0) bytesPerSec = song.bitrate * 1000L / 8L;  // 标准 Subsonic 返回 kbps
        else if (song.durationSec > 0 && estimateBytes(song) > 0) {
            bytesPerSec = estimateBytes(song) / song.durationSec;
        }
        // 给 BASS 的节奏只比播放略快（1.25x），并给 6 秒初始余量；上限同时兜底低码率/估算误差。
        final long byteRateLimit = bytesPerSec > 0
                ? Math.max(48L * 1024L, (long) (bytesPerSec * 1.25d)) : 0L;
        final long initialBurst = bytesPerSec > 0
                ? Math.max(128L * 1024L, bytesPerSec * 6L) : 0L;
        final String proxyUrl;
        try {
            proxyUrl = LocalCacheProxy.register(part, out, FormatSupport.suffixOf(song), state,
                    byteRateLimit, initialBurst);
        } catch (Throwable t) {
            PlayLog.w(TAG, "边下边播：启动本地代理失败，回退整首下载 song=" + song.id, t);
            downloadThenPlay(song, sourceUrl);
            return;
        }
        cacheSongId = song.id;
        cacheDownloaded = 0;
        cacheTotal = (int) Math.min((long) Integer.MAX_VALUE, estimateBytes(song));
        cacheBps = 0;
        foregroundDownloadId = song.id;
        final int taskSeq = ++progressiveSeq;
        acquireDownloadWake();
        PlayLog.w(TAG, "大文件（约 " + (estimateBytes(song) / 1024 / 1024)
                + "MB）→ 边下边播并写入磁盘（BASS 预读 "
                + (byteRateLimit / 1024) + " KB/s，初始余量 " + (initialBurst / 1024)
                + " KB）song=" + song.id);

        // 先用代理 URL 建 BASS 流；真正的下载线程立刻启动，代理会等首个响应头与数据。
        startWithBass(song, proxyUrl, false, true);
        final int gen = bassGen;
        currentProxyUrl = proxyUrl;
        notifyProgress();
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    ok = downloadToFile(sourceUrl, out, "前台", song, -1, state);
                } catch (Throwable t) {
                    PlayLog.w(TAG, "边下边播：写盘线程异常 song=" + song.id, t);
                }
                state.finish(ok);
                final boolean okFinal = ok;
                final long total = out.exists() ? out.length() : 0;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (state == activeProgressiveState) activeProgressiveState = null;
                        boolean stillOwner = taskSeq == progressiveSeq;
                        if (stillOwner) {
                            boolean owned = song.id != null && song.id.equals(foregroundDownloadId);
                            clearDownloadProgress(song.id);
                            clearForegroundDownload(song.id);
                            if (owned) releaseDownloadWake();
                        }
                        if (gen != bassGen) {
                            PlayLog.w(TAG, "边下边播：下载收尾但播放代次已变化 song=" + song.id
                                    + " ok=" + okFinal + " 文件保留供下次命中");
                            return;
                        }
                        if (!okFinal) {
                            PlayLog.w(TAG, "边下边播：原始文件落盘失败 song=" + song.id);
                            Item curNow = current();
                            if (playWhenReady && curNow != null && song.id.equals(curNow.id)) {
                                markNetworkInterrupted("网络中断，等待网络恢复后续播…");
                            } else if (curNow != null && song.id.equals(curNow.id)) {
                                notifyError("原始文件缓存失败，正在尝试网络重试…");
                            }
                            return;
                        }
                        PlayLog.w(TAG, "边下边播：原始文件落盘完成 " + (total / 1024)
                                + " KB → 切换本地文件流 song=" + song.id);
                        handoffToLocalFile(song, out, gen, proxyUrl);
                    }
                });
            }
        }, "progressive-cache-" + song.id).start();
    }

    /** 下载完成后把正在播放的代理 URL 流切到本地文件流，释放 URL 流的整首 BASS Native 缓冲。 */
    private void handoffToLocalFile(final Item song, final java.io.File file, final int gen,
                                    final String proxyUrl) {
        handoffToLocalFile(song, file, gen, proxyUrl, 0);
    }

    private void handoffToLocalFile(final Item song, final java.io.File file, final int gen,
                                    final String proxyUrl, final int attempt) {
        if (gen != bassGen || current() == null || song.id == null
                || !song.id.equals(current().id)) return;
        if (bassStream == 0) {
            // 下载可能比代理流的 BASS_StreamCreateURL 返回更早；等流创建完成再切，避免互相覆盖 bassStream。
            if (attempt < 300) {
                main.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        handoffToLocalFile(song, file, gen, proxyUrl, attempt + 1);
                    }
                }, 100);
            } else {
                PlayLog.w(TAG, "边下边播：等待代理流建立超时，暂不切换本地流 song=" + song.id);
            }
            return;
        }
        final String suffix = FormatSupport.suffixOf(song);
        final boolean dsd = "dsf".equals(suffix) || "dff".equals(suffix);
        final String path = file.getAbsolutePath();
        bassExec.execute(new Runnable() {
            @Override
            public void run() {
                final long nh = dsd ? BassNative.nativeDsdCreateFile(path)
                        : BassNative.nativeStreamCreateFile(path);
                final int createErr = nh == 0 ? BassNative.nativeErrorCode() : 0;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != bassGen || current() == null || song.id == null
                                || !song.id.equals(current().id)) {
                            if (nh != 0) {
                                try {
                                    BassNative.nativeStop(nh);
                                    BassNative.nativeFreeStream(nh);
                                } catch (Throwable ignored) {
                                }
                            }
                            return;
                        }
                        if (nh == 0) {
                            PlayLog.w(TAG, "边下边播：本地建流失败 code=" + createErr
                                    + "（继续用原 URL 流）song=" + song.id);
                            return;
                        }
                        long old = bassStream;
                        int pos = old != 0 ? positionMs() : positionMs;
                        // 代理 BLOCK 流不可 seek：起播断点/断流恢复/用户拖动都记在 pendingProxySeekMs，
                        // 切到完整本地文件流后用这个目标位置定位。
                        final int targetPos = pendingProxySeekMs > 0 ? pendingProxySeekMs : pos;
                        boolean shouldPlay = playWhenReady;
                        BassNative.nativeSetVolume(nh,
                                Math.max(0f, Math.min(1f, volumePercent / 100f)) * duckFactor);
                        if (targetPos > 0) BassNative.nativeSeekSec(nh, targetPos / 1000.0);
                        if (old != 0) {
                            try {
                                BassNative.nativeStop(old);
                            } catch (Throwable ignored) {
                            }
                        }
                        boolean started = false;
                        if (shouldPlay) started = BassNative.nativePlay(nh, false);
                        if (shouldPlay && !started) {
                            // 本地流失效：恢复原 URL 流，不能让正在播放的音乐停掉。
                            if (old != 0) {
                                try {
                                    BassNative.nativePlay(old, false);
                                } catch (Throwable ignored) {
                                }
                            }
                            try {
                                BassNative.nativeFreeStream(nh);
                            } catch (Throwable ignored) {
                            }
                            PlayLog.w(TAG, "边下边播：本地流启动失败，继续使用原 URL 流 song=" + song.id);
                            return;
                        }
                        bassStream = nh;
                        playing = shouldPlay && started;
                        currentStreamBlocking = false;
                        networkInterrupted = false;
                        networkResumeMs = 0;
                        if (old != 0 && old != nh) {
                            try {
                                BassNative.nativeFreeStream(old);
                            } catch (Throwable ignored) {
                            }
                        }
                        if (proxyUrl.equals(currentProxyUrl)) currentProxyUrl = "";
                        LocalCacheProxy.unregisterUrl(proxyUrl);
                        bassLastPos = targetPos;
                        positionMs = targetPos;
                        restoreSeekMs = 0;
                        pendingProxySeekMs = 0;
                        bassStallTicks = 0;
                        bassFrozenTicks = 0;
                        bassEndTicks = 0;
                        bassCompletionHandled = false;
                        if (playing) {
                            acquireWake();
                            main.removeCallbacks(ticker);
                            main.post(ticker);
                        }
                        if (targetPos > 0) seekAfterStart(nh, targetPos);
                        saveProgressOnly();
                        PlayLog.w(TAG, "边下边播完成 → 切换本地文件流并释放 BASS URL 缓冲 song="
                                + song.id + " pos=" + targetPos + " playing=" + playing);
                        lastResourceLogAt = 0;
                        logResourceSnapshotIfDue();
                        notifyProgress();
                    }
                });
            }
        });
    }

    /**
     * 「先下载后播」：用于 BASS 报 UNSTREAMABLE 的文件（如 moov 在末尾的 M4A）。
     * 下载到应用缓存目录，再用本地文件建流；后台预下载过或播过一次就直接命中缓存，秒开。
     */
    private void downloadThenPlay(final Item song, final String url) {
        try {
            final java.io.File out = cacheFileFor(song);
            if (out == null) {
                preparing = false;
                buffering = false;
                notifyError("无法准备下载：缓存目录不可用");
                return;
            }
            if (out.exists() && out.length() > 20000) {      // 命中缓存（含后台预下载好的）
                PlayLog.w(TAG, "命中下载缓存 " + out.getName() + " (" + out.length() + " B)");
                startWithBassLocal(song, out.getAbsolutePath());
                return;
            }
            buffering = true;
            notifyError("正在下载到本机后播放…");
            // 下载进度（缓冲浮层/进度条用）：cachePercent 依赖这三个字段
            cacheSongId = song.id;
            cacheDownloaded = 0;
            cacheTotal = (int) Math.min((long) Integer.MAX_VALUE, estimateBytes(song));
            notifyProgress();
            acquireDownloadWake();   // 慢速下载可能几分钟：息屏后不能被休眠打断
            foregroundDownloadId = song.id;   // 后台预取看到这个就让位
            final int gen = bassGen;   // 下载期间用户可能已经切歌：对不上就丢弃，别抢播
            new Thread(new Runnable() {
                @Override
                public void run() {
                    final boolean okf = downloadToFile(url, out, "前台", song);
                    final long tot = out.length();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (okf) {
                                if (gen != bassGen) {
                                    PlayLog.w(TAG, "丢弃过期下载（期间已切歌）song=" + song.id);
                                    clearDownloadProgress(song.id);
                                    clearForegroundDownload(song.id);
                                    releaseDownloadWake();
                                    return;
                                }
                                PlayLog.w(TAG, "下载完成 " + (tot / 1024) + " KB → 本地播放 song=" + song.id);
                                clearDownloadProgress(song.id);
                                clearForegroundDownload(song.id);
                                releaseDownloadWake();
                                startWithBassLocal(song, out.getAbsolutePath());
                            } else {
                                clearDownloadProgress(song.id);
                                clearForegroundDownload(song.id);
                                releaseDownloadWake();
                                Item curNow = current();
                                if (playWhenReady && curNow != null && song.id != null
                                        && song.id.equals(curNow.id)) {
                                    markNetworkInterrupted("网络中断，等待网络恢复后续播…");
                                } else {
                                    buffering = false;
                                    notifyError("下载失败，无法播放此曲");
                                    notifyProgress();
                                }
                            }
                        }
                    });
                }
            }).start();
        } catch (Throwable e) {
            preparing = false;
            buffering = false;
            notifyError("无法准备下载：" + e.getMessage());
        }
    }

    /** 用本地文件建 BASS 流（供「先下载后播」使用） */
    private void startWithBassLocal(Item song, String path) {
        try {
            currentStreamBlocking = false;
            networkInterrupted = false;
            networkResumeMs = 0;
            // ★★ BASS_Init 是懒执行的（原先只在「后台建流」那条路上调用），
            // 而「缓存命中 → 本地播放」是直接建本地流、绕过了它 ——
            // 于是首次播放（BASS 尚未初始化）必然报 **错误码 8 = BASS_ERROR_INIT**。
            // 真机反馈「本地播放失败(错误码 8)」就是这个。建本地流前先确保初始化。
            if (!bassInited) {
                bassInited = BassNative.nativeInit(-1, 44100);
                if (!bassInited) {
                    preparing = false;
                    buffering = false;
                    PlayLog.w(TAG, "本地播放前 BASS 初始化失败");
                    notifyError("BASS 初始化失败（错误码 " + BassNative.nativeErrorCode() + "）");
                    return;
                }
            }
            releasePlayer();
            bassStallTicks = 0;
            bassCompletionHandled = false;
            String suffix = FormatSupport.suffixOf(song);
            boolean dsd = "dsf".equals(suffix) || "dff".equals(suffix);
            bassStream = dsd ? BassNative.nativeDsdCreateFile(path)
                             : BassNative.nativeStreamCreateFile(path);
            if (bassStream == 0) {
                int err = BassNative.nativeErrorCode();
                preparing = false;
                buffering = false;
                PlayLog.w(TAG, "本地建流失败 code=" + err + " path=" + path);
                notifyError("本地播放失败（错误码 " + err + "）");
                return;
            }
            BassNative.nativeSetVolume(bassStream,
                    Math.max(0f, Math.min(1f, volumePercent / 100f)) * duckFactor);
            if (restoreSeekMs > 0) BassNative.nativeSeekSec(bassStream, restoreSeekMs / 1000.0);
            preparing = false;
            if (playWhenReady && !acquireFocus()) {
                playing = false;
                buffering = false;
                notifyError("无法获取音频焦点，已暂停（可能有其他应用正在播放）");
                return;
            }
            // ★ 建流是异步的：这期间用户可能已按暂停（playWhenReady=false）。以前无条件 nativePlay
            //   → 真的出声，但 playing=false（不取唤醒锁、不跑心跳）→「暂停了还在放」且放完不切歌。
            boolean ok;
            if (playWhenReady) {
                ok = BassNative.nativePlay(bassStream, true);
            } else {
                ok = true;                   // 流建好了但用户已暂停：保持暂停、不要出声
                PlayLog.w(TAG, "建流完成时用户已暂停，保持暂停 song=" + song.id);
            }
            playing = ok && playWhenReady;
            if (playing) acquireWake();
            buffering = false;
            PlayLog.w(TAG, "BASS 本地播放 song=" + song.id + " suffix=" + suffix + " ok=" + ok
                    + " dur=" + BassNative.nativeDurationSec(bassStream));
            if (playing) {
                main.removeCallbacks(ticker);
                main.post(ticker);
                scrobble(song, false);
                lastStateSaveAt = android.os.SystemClock.elapsedRealtime();
                saveState();
            }
            notifyProgress();
        } catch (Throwable e) {
            preparing = false;
            buffering = false;
            PlayLog.w(TAG, "本地播放异常", e);
            notifyError("本地播放异常：" + e.getMessage());
        }
    }

    private void releaseBassStream() {
        // 作废在途建流：旧句柄回来时 gen 已对不上，会被丢弃，不会覆盖新流。
        bassGen++;
        bassPendingTrackId = "";
        if (bassStream != 0) {
            try {
                BassNative.nativeStop(bassStream);
                BassNative.nativeFreeStream(bassStream);
            } catch (Throwable ignored) {
            }
            bassStream = 0;
        }
        String proxy = currentProxyUrl;
        currentProxyUrl = "";
        if (proxy != null && proxy.length() > 0) {
            LocalCacheProxy.unregisterUrl(proxy);
        }
        currentStreamBlocking = false;
    }

    private void applyVolume() {
        float v0 = Math.max(0f, Math.min(1f, volumePercent / 100f)) * duckFactor;
        if (bassStream != 0) {
            BassNative.nativeSetVolume(bassStream, v0);
            return;
        }
        if (mp == null) return;
        try {
            float v = Math.max(0f, Math.min(1f, volumePercent / 100f)) * duckFactor;
            mp.setVolume(v, v);
            Log.i(TAG, "setVolume=" + v + " (percent=" + volumePercent + " duck=" + duckFactor + ")");
        } catch (Exception ignored) {
        }
    }

    /** 临时压低音量（音频焦点被 duck 时用）：只影响本次输出，不写入设置 */
    public void setDuckFactor(float factor) {
        duckFactor = Math.max(0f, Math.min(1f, factor));
        applyVolume();
    }

    public void toggle() {
        if (playing) pause();
        else resume();
    }

    public void pause() {
        focusAutoPaused = false;   // 用户主动暂停：之后焦点回来也不该自己续播
        Item pcur = current();
        positionMs = positionMs();
        durationMs = durationMs();
        PlayLog.w(TAG, "暂停 song=" + (pcur == null ? "?" : pcur.id) + " pos=" + positionMs
                + " (调用方：用户/通知栏/蓝牙断开)");
        playWhenReady = false;
        if (bassStream != 0) BassNative.nativePause(bassStream);
        if (mp != null && playing) {
            try {
                mp.pause();
            } catch (Exception ignored) {
            }
        }
        playing = false;
        main.removeCallbacks(ticker);
        releaseBassNext();          // 暂停了就别再预取下一首（白耗流量与射频）
        releaseWake();
        abandonFocus();
        if (pcur != null) {
            main.removeCallbacks(releasePausedStream);
            main.postDelayed(releasePausedStream, PAUSE_RELEASE_DELAY_MS);
        }
        notifyProgress();
        saveState();
    }

    public void resume() {
        main.removeCallbacks(releasePausedStream);
        Item cur = current();
        if (cur == null) {
            // 队列为空：尝试恢复上次队列
            if (!restoreLastQueue()) return;
            startCurrent(restoreSeekMs);
            return;
        }
        PlayLog.w(TAG, "继续播放 song=" + cur.id + " pos=" + positionMs);
        playWhenReady = true;
        // 上一次因网络中断停下（BASS 流仍停在 STALLED/STOPPED）：按保存的断点重新起播，
        // 不能简单 nativePlay 旧流 —— 旧代理连接已随下载线程失败而结束。
        if (networkInterrupted) {
            int pos = Math.max(0, networkResumeMs);
            networkInterrupted = false;
            networkResumeMs = 0;
            startCurrent(pos);
            return;
        }
        // 建流还在后台线程跑（bassStream 尚未赋值）：这次 resume 只记下「想播」即可。
        // 否则会再起一条流、作废原来那条 —— 反复 resume 就变成跳歌雪崩。
        if (bassStream == 0 && mp == null && (preparing || buffering)) {
            notifyProgress();
            return;
        }
        if (bassStream != 0) {
            if (!acquireFocus()) return;
            BassNative.nativePlay(bassStream, false);
            playing = true;
            acquireWake();
            main.removeCallbacks(ticker);
            main.post(ticker);
            lastStateSaveAt = android.os.SystemClock.elapsedRealtime();
            saveState();
            notifyProgress();
            return;
        }
        if (mp == null) {
            startCurrent(positionMs);
            return;
        }
        if (preparing) return;
        try {
            if (!acquireFocus()) return;
            mp.start();
            playing = true;
            acquireWake();
            main.removeCallbacks(ticker);
            main.post(ticker);
            lastStateSaveAt = android.os.SystemClock.elapsedRealtime();
            saveState();
            Item c = current();
            scrobble(c, false);
        } catch (Exception e) {
            // 播放器状态异常，重建
            startCurrent(positionMs);
        }
        notifyProgress();
    }


    private void stopInternal() {
        main.removeCallbacks(releasePausedStream);
        playing = false;
        buffering = false;
        focusAutoPaused = false;
        main.removeCallbacks(ticker);
        releasePlayer();
        releaseWake();
        abandonFocus();
        positionMs = 0;
        durationMs = 0;
    }

    private void releasePlayer() {
        releaseBassStream();
        releaseBassNext();
        if (mp != null) {
            try {
                mp.reset();
                mp.release();
            } catch (Exception ignored) {
            }
            mp = null;
        }
    }

    public void next() {
        if (queue.isEmpty()) return;
        if (mode == MODE_SHUFFLE) {
            shuffleHistory.add(index);
            index = randomIndex();
        } else {
            index++;
            if (index >= queue.size()) {
                if (mode == MODE_REPEAT_ALL || mode == MODE_SEQUENTIAL) index = 0;
                else index = queue.size() - 1;
            }
        }
        startCurrent(0);
    }

    public void previous() {
        if (queue.isEmpty()) return;
        if (positionMs > 5000) {
            seekTo(0);
            return;
        }
        if (mode == MODE_SHUFFLE && !shuffleHistory.isEmpty()) {
            index = shuffleHistory.remove(shuffleHistory.size() - 1);
            if (index < 0 || index >= queue.size()) index = 0;
        } else {
            index--;
            if (index < 0) index = queue.size() - 1;
        }
        startCurrent(0);
    }

    /**
     * 「服务器上找不到文件 / 打不开」这类错误：提示 + 自动跳下一首。
     * 连续失败 5 次就停下报错 —— 否则整库失效时会疯狂跳歌、用户不知道发生了什么。
     * @return true 表示已接管（调用方应直接 return，不要再报错）
     */
    private boolean skipBrokenTrack(String why) {
        if (consecutivePlayFailures >= 5) {
            notifyError("连续 5 首都无法播放，已停止（" + why + "）");
            return false;
        }
        consecutivePlayFailures++;
        PlayLog.w(TAG, "跳过无法播放的曲目（" + why + "）连续失败=" + consecutivePlayFailures);
        notifyError(why + "，已自动跳过");
        nextAuto();
        return true;
    }

    /**
     * 单曲循环：把当前这条流 seek 回开头接着播，成功返回 true。
     *
     * <p>为什么要复用而不是重建：BASS 的流只在内存里缓冲（30 秒余量），播完不落盘，
     * 重建 = **整首歌重新下载一遍**。循环一首 1620kbps 的 flac，一圈就是几十 MB 的纯重复流量。
     */
    private boolean replayCurrentBySeek() {
        if (bassStream == 0) return false;
        try {
            boolean seeked = BassNative.nativeSeekSec(bassStream, 0);
            if (currentStreamBlocking && !seeked) return false;   // BLOCK 流不可定位：重新起播
            if (!acquireFocus()) return false;
            if (!BassNative.nativePlay(bassStream, false)) return false;
            positionMs = 0;
            bassCompletionHandled = false;
            bassEndTicks = 0;
            bassLastPos = 0;
            bassStallTicks = 0;
            bassRetryCount = 0;
            bassNetRetry = 0;
            scrobbledCurrent = false;
            playWhenReady = true;
            playing = true;
            PlayLog.w(TAG, "单曲循环：复用同一条流（省掉一次整首下载）");
            notifyProgress();
            main.removeCallbacks(ticker);
            main.post(ticker);
            return true;
        } catch (Throwable t) {
            PlayLog.w(TAG, "复用流转失败，改为重建", t);
            return false;
        }
    }

    /**
     * 从指定位置**本地**起播当前曲目。
     *
     * <p>给 DLNA 推送用：推送结束（用户点停止 / 音箱掉线）时把播放交回手机，
     * 从音箱最后播到的位置接着放 —— 用户预期是「断开后回到手机播放」，
     * 而不是停在暂停状态（真机反馈）。
     */
    public void playLocallyFrom(int positionMs) {
        startCurrent(Math.max(0, positionMs));
    }

    /**
     * 把队列索引往前/往后挪一首，但**不本地起播** —— 给 DLNA 推送用：
     * 音箱那边播完一首时，App 只需推进队列并把新的一首推给音箱，本地不该出声。
     *
     * @return 新的当前曲目；队列为空返回 null
     */
    public Item advanceForCast(boolean forward) {
        if (queue.isEmpty()) return null;
        if (mode == MODE_SHUFFLE) {
            shuffleHistory.add(index);
            index = randomIndex();
        } else {
            index += forward ? 1 : -1;
            if (index >= queue.size()) {
                if (mode == MODE_REPEAT_ALL || mode == MODE_SEQUENTIAL) index = 0;
                else index = queue.size() - 1;
            }
            if (index < 0) index = queue.size() - 1;
        }
        notifyQueue();
        notifyTrack();
        return current();
    }

    private void nextAuto() {
        if (queue.isEmpty()) return;
        if (mode == MODE_REPEAT_ONE) {
            if (replayCurrentBySeek()) return;   // 能复用就复用，别重新下载
            startCurrent(0);
            return;
        }
        if (mode == MODE_SHUFFLE) {
            shuffleHistory.add(index);
            index = randomIndex();
            startCurrent(0);
            return;
        }
        index++;
        if (index >= queue.size()) {
            if (mode == MODE_REPEAT_ALL) {
                index = 0;
                startCurrent(0);
            } else {
                index = queue.size() - 1;
                stopInternal();
                notifyTrack();
                notifyProgress();
                saveState();
            }
            return;
        }
        startCurrent(0);
    }

    private void onTrackFinished() {
        consecutivePlayFailures = 0;   // 正常播完一首 → 失败计数清零
        Item cur = current();
        scrobble(cur, true);
        PlayLog.w(TAG, "曲目播完 song=" + (cur == null ? "?" : cur.id)
                + " mode=" + mode + " index=" + index + "/" + queue.size());
        positionMs = durationMs;
        notifyProgress();
        nextAuto();
    }

    private int randomIndex() {
        if (queue.size() <= 1) return 0;
        int r = random.nextInt(queue.size());
        if (r == index) r = (r + 1) % queue.size();
        return r;
    }

    public void playAt(int i) {
        if (i < 0 || i >= queue.size()) return;
        index = i;
        startCurrent(0);
    }

    public void seekTo(int ms) {
        restoreSeekMs = 0;
        pendingProxySeekMs = 0;
        positionMs = Math.max(0, ms);
        if (bassStream != 0) {
            if (currentStreamBlocking) {
                // 代理 BLOCK 流不可 seek：先记下目标，下载完成切本地文件流时定位到该位置。
                pendingProxySeekMs = positionMs;
                notifyProgress();
                return;
            }
            BassNative.nativeSeekSec(bassStream, positionMs / 1000.0);
            notifyProgress();
            saveProgressOnly();
            return;
        }
        if (mp != null && !preparing) {
            try {
                mp.seekTo(positionMs);
            } catch (Exception ignored) {
            }
        }
        notifyProgress();
        saveProgressOnly();
    }


    public void setMode(int m) {
        mode = ((m % 4) + 4) % 4;
        library.settings().setPlayMode(mode);
        notifyMode();
    }

    public void cycleMode() {
        setMode(mode + 1);
    }

    public void setVolumePercent(int percent) {
        volumePercent = Math.max(0, Math.min(100, percent));
        library.settings().setVolume(volumePercent);
        applyVolume();
    }

    public int volumePercent() {
        return volumePercent;
    }

    // ---------------- scrobble / 位置记忆 ----------------

    private void maybeScrobble() {
        if (scrobbledCurrent || durationMs <= 0) return;
        Item cur = current();
        if (cur == null) return;
        // 播放超过一半或 4 分钟即上报一次
        if (positionMs > durationMs / 2 || positionMs > 4 * 60 * 1000) {
            scrobbledCurrent = true;
            scrobble(cur, true);
        }
    }

    /** 持久化「当前曲目 + 位置 + 队列」 */
    public void saveState() {
        try {
            JSONObject o = new JSONObject();
            Item cur = current();
            o.put("songId", cur == null ? "" : cur.id);
            o.put("position", positionMs);
            o.put("index", index);
            JSONArray q = new JSONArray();
            for (Item it : queue) {
                JSONObject s = new JSONObject();
                s.put("id", it.id);
                s.put("title", it.title);
                s.put("artist", it.artist);
                s.put("artistId", it.artistId);
                s.put("album", it.album);
                s.put("albumId", it.albumId);
                s.put("coverArt", it.coverArt);
                s.put("duration", it.durationSec);
                // ★ 格式信息必须一起存：服务端对 APE/DSD 只给 contentType 不给 suffix，
                //   恢复队列时若丢掉它们，「本地」标志、缓存文件名、DSD 专用建流函数就全错了。
                s.put("suffix", it.suffix);
                s.put("contentType", it.contentType);
                s.put("bitrate", it.bitrate);
                s.put("starred", it.starred);
                // 直连流（电台）的地址也要存：否则恢复队列后这首放不出来
                s.put("streamUrl", it.streamUrl);
                s.put("homepageUrl", it.homepageUrl);
                q.put(s);
            }
            o.put("queue", q);
            o.put("playing", playing);
            o.put("savedAt", System.currentTimeMillis());
            // ★ 必须 commit()（同步落盘）而不是 apply()：
            //   apply() 是异步写盘，MIUI 省电/force-stop 这种**硬杀**会在落盘前把进程干掉，
            //   实测「存档写了 autoResumeOk=true，10 秒后被杀再启动读出来是 false」，
            //   连带队列/位置也可能恢复到旧值。存档很小（几 KB），同步写代价可忽略。
            boolean ok;
            ok = sp.edit().putString("state", o.toString()).commit();
            // 正在播 → 记下「这是被系统杀掉时该续播的状态」；
            // 用户主动划掉任务/按停止会清掉这个标记（见 markUserStopped）
            if (playing && !sp.getBoolean("autoResumeOk", false)) {
                ok = sp.edit().putBoolean("autoResumeOk", true).commit();
            }
            PlayLog.w(TAG, "存档 song=" + (cur == null ? "无" : cur.id) + " pos=" + positionMs
                    + " playing=" + playing + " 落盘=" + ok);
            saveProgressOnly();
        } catch (Exception ignored) {
        }
    }

    /**
     * 冷启动/服务被系统重启时：判断「上次正在播 + 刚刚被系统杀掉」→ 自动续播。
     *
     * <p>MIUI 的「自动省电」会在后台直接杀进程（真机 2026-09-20 一天 4 次，
     * ApplicationExitInfo 里全是 AutoPowerKill，前台服务也照杀），用户听到的就是
     * 「音乐突然没了」。这里在 5 分钟内接上；用户自己划掉任务或按过停止就不会自动响。
     */
    public boolean autoResumeIfKilled() {
        try {
            PlayLog.init(appCtx);
            if (playing || preparing || buffering || bassStream != 0 || mp != null) return false;
            boolean flag = sp.getBoolean("autoResumeOk", false);
            String raw = sp.getString("state", "");
            PlayLog.w(TAG, "冷启动续播检查：autoResumeOk=" + flag + " 状态长度="
                    + (raw == null ? 0 : raw.length()));
            if (!flag) return false;
            if (raw == null || raw.length() == 0) {
                PlayLog.w(TAG, "自动续播跳过：没有持久化状态");
                sp.edit().putBoolean("autoResumeOk", false).apply();
                return false;
            }
            JSONObject o = new JSONObject(raw);
            boolean resumePlaying = o.optBoolean("playing", false);
            long savedAt = o.optLong("savedAt", 0);
            int resumePos = positionMs;
            int resumeIndex = index;
            // 轻量进度每 15 秒更新一次，通常比全量队列状态新：以它为准（曲目、位置、播放状态）。
            try {
                String prog = progressSp.getString("progress", "");
                if (prog != null && prog.length() > 0) {
                    String[] f = prog.split("\t");
                    if (f.length >= 5) {
                        long pSavedAt = Long.parseLong(f[3]);
                        if (pSavedAt >= savedAt) {
                            resumePlaying = "1".equals(f[4]);
                            resumeIndex = Integer.parseInt(f[1]);
                            resumePos = Integer.parseInt(f[2]);
                            savedAt = pSavedAt;
                            for (int i = 0; i < queue.size(); i++) {
                                if (queue.get(i).id != null && queue.get(i).id.equals(f[0])) {
                                    resumeIndex = i;
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            if (!resumePlaying) {
                PlayLog.w(TAG, "自动续播跳过：上次不是播放中");
                sp.edit().putBoolean("autoResumeOk", false).apply();
                return false;
            }
            long age = System.currentTimeMillis() - savedAt;
            if (savedAt <= 0 || age > AUTO_RESUME_WINDOW_MS) {
                PlayLog.w(TAG, "自动续播跳过：状态太旧（" + (age / 1000) + " 秒）");
                sp.edit().putBoolean("autoResumeOk", false).apply();
                return false;
            }
            if (current() == null) {
                PlayLog.w(TAG, "自动续播跳过：没有当前曲目");
                sp.edit().putBoolean("autoResumeOk", false).apply();
                return false;
            }
            if (resumeIndex >= 0 && resumeIndex < queue.size()) index = resumeIndex;
            positionMs = Math.max(0, resumePos);
            restoreSeekMs = positionMs;
            PlayLog.w(TAG, "检测到上次被系统杀掉时正在播放 → 自动续播 song=" + current().id
                    + " pos=" + positionMs + "（" + (age / 1000) + " 秒前）");
            playWhenReady = true;
            networkInterrupted = false;
            networkResumeMs = 0;
            startCurrent(positionMs);
            return true;
        } catch (Throwable t) {
            PlayLog.w(TAG, "自动续播失败", t);
            return false;
        }
    }

    /**
     * 是否已经有「用户刚发起、正在起播」的播放。
     *
     * <p>用途：PlaybackService 可能比播放请求晚创建（点歌时 startForegroundService 才拉起服务）。
     * 此时 onCreate 里再去恢复旧队列/自动续播，会把刚点的新歌顶掉 —— 用户看到的就是
     * 「点了 A，结果放回上次那首」。有活动播放时跳过恢复。
     */
    public boolean hasActivePlayback() {
        return current() != null && (playing || preparing || buffering
                || playWhenReady || bassStream != 0 || mp != null);
    }

    /** 用户主动收场（划掉任务 / 通知栏停止）：不要自动续播 */
    public void markUserStopped() {        PlayLog.w(TAG, "标记用户主动收场（清掉自动续播标志）");
        // 同样要同步落盘：不然「划掉任务后又被系统拉起」时可能还是旧值 → 自动响了
        sp.edit().putBoolean("autoResumeOk", false).commit();
    }

    /** 启动时恢复上次队列与位置（不自动播放） */
    public boolean restoreLastQueue() {
        try {
            String raw = sp.getString("state", "");
            if (raw == null || raw.length() == 0) return false;
            JSONObject o = new JSONObject(raw);
            JSONArray q = o.optJSONArray("queue");
            if (q == null || q.length() == 0) return false;
            queue.clear();
            for (int i = 0; i < q.length(); i++) {
                JSONObject s = q.optJSONObject(i);
                if (s == null) continue;
                Item it = Item.song();
                it.id = s.optString("id", "");
                it.title = s.optString("title", "");
                it.artist = s.optString("artist", "");
                it.artistId = s.optString("artistId", "");
                it.album = s.optString("album", "");
                it.albumId = s.optString("albumId", "");
                it.coverArt = s.optString("coverArt", "");
                it.durationSec = s.optInt("duration", 0);
                it.suffix = s.optString("suffix", "");
                it.contentType = s.optString("contentType", "");
                it.bitrate = s.optInt("bitrate", 0);
                it.starred = s.optBoolean("starred", false);
                it.streamUrl = s.optString("streamUrl", "");
                it.homepageUrl = s.optString("homepageUrl", "");
                if (it.streamUrl.length() > 0) it.kind = Item.RADIO;   // 直连流恢复成电台类型
                StringBuilder sb = new StringBuilder();
                if (it.artist.length() > 0) sb.append(it.artist);
                if (it.album.length() > 0) {
                    if (sb.length() > 0) sb.append(" · ");
                    sb.append(it.album);
                }
                it.subtitle = sb.toString();
                queue.add(it);
            }
            index = Math.max(0, Math.min(o.optInt("index", 0), queue.size() - 1));
            restoreSeekMs = o.optInt("position", 0);
            positionMs = restoreSeekMs;
            notifyQueue();
            notifyTrack();
            notifyProgress();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 本地书签：把「歌曲 + 播放位置」存到本机（与 Pages.localBookmarks 的格式一致） */
    public void saveBookmark(Item song, int positionMs) {
        if (song == null || song.id == null || song.id.length() == 0) return;
        try {
            SharedPreferences bsp = appCtx.getSharedPreferences("sp_history", Context.MODE_PRIVATE);
            JSONArray in;
            try {
                in = new JSONArray(bsp.getString("bookmarks", "[]"));
            } catch (Exception e) {
                in = new JSONArray();
            }
            JSONArray out = new JSONArray();
            JSONObject o = new JSONObject();
            o.put("id", song.id);
            o.put("title", song.title);
            o.put("artist", song.artist);
            o.put("artistId", song.artistId);
            o.put("album", song.album);
            o.put("albumId", song.albumId);
            o.put("coverArt", song.coverArt);
            o.put("duration", song.durationSec);
            o.put("suffix", song.suffix);
            o.put("contentType", song.contentType);
            o.put("bitrate", song.bitrate);
            o.put("position", positionMs);
            o.put("at", System.currentTimeMillis());
            out.put(o);
            for (int i = 0; i < in.length() && out.length() < 100; i++) {
                JSONObject e = in.optJSONObject(i);
                if (e != null && !song.id.equals(e.optString("id", ""))) out.put(e);
            }
            bsp.edit().putString("bookmarks", out.toString()).apply();
        } catch (Exception ignored) {
        }
    }


    /** 打乱队列 */
    public void shuffleQueue() {
        if (queue.size() <= 1) return;
        Item cur = current();
        Collections.shuffle(queue, random);
        if (cur != null) index = queue.indexOf(cur);
        notifyQueue();
    }
}
