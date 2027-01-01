package com.lixscn.subsonicplayer.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import com.lixscn.subsonicplayer.MainActivity;
import com.lixscn.subsonicplayer.R;
import com.lixscn.subsonicplayer.core.Http;
import com.lixscn.subsonicplayer.core.Item;
import com.lixscn.subsonicplayer.core.Library;
import com.lixscn.subsonicplayer.core.Lyrics;
import com.lixscn.subsonicplayer.core.LyricsProvider;
import com.lixscn.subsonicplayer.core.PlayLog;
import com.lixscn.subsonicplayer.core.Settings;

/**
 * 后台播放服务：前台服务 + MediaSession + 通知栏/锁屏控制。
 *
 * 播放逻辑在 {@link Player}（进程内单例），本服务只负责：
 * 1. 以前台服务身份保活，保证息屏/切后台后继续播放；
 * 2. 向系统暴露 MediaSession（通知栏、锁屏、蓝牙耳机按键）；
 * 3. 处理音频焦点与耳机拔出。
 */
public class PlaybackService extends Service implements Player.Listener {

    private static final String TAG = "PlaybackService";
    private static final String CHANNEL_ID = "sp_playback";
    private static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_PLAY_PAUSE = "com.lixscn.subsonicplayer.PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.lixscn.subsonicplayer.NEXT";
    public static final String ACTION_PREV = "com.lixscn.subsonicplayer.PREV";
    public static final String ACTION_STOP = "com.lixscn.subsonicplayer.STOP";

    private Player player;
    private Library library;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean hasFocus;
    private boolean foregroundStarted;

    private Bitmap artwork;
    private String artworkSongId = "";

    /** 蓝牙/车载歌词（AVRCP 没有歌词字段，只能借用标题/专辑行） */
    private final LyricsProvider btLyricsProvider = new LyricsProvider();
    private final java.util.HashMap<String, Lyrics> btLyricsCache = new java.util.HashMap<String, Lyrics>();
    private Lyrics btLyrics;
    private String btLyricsSongId = "";
    /** 当前已发出去的歌词行（空 = 还没到第一行/无同步歌词） */
    private String btLine = "";
    private int btLineIndex = -1;
    /** 上次看到的歌词模式（设置页改完要能立刻生效，不必等换歌） */
    private int btMode = -1;
    /** 切歌时播放器还在建流，先发的是暂停态元数据；真正起播后需要再把标题/时长重发一次。 */
    private boolean metadataRefreshPending;

    private BroadcastReceiver noisyReceiver;

    private final Handler main = new Handler(Looper.getMainLooper());

    /** DLNA 推送状态变化：通知栏/锁屏也要跟着刷新（推送中本地心跳是停的） */
    private final com.lixscn.subsonicplayer.core.dlna.DlnaController.Listener dlnaListener =
            new com.lixscn.subsonicplayer.core.dlna.DlnaController.Listener() {
                @Override
                public void onCastChanged() {
                    updateSessionState();
                    updateNotification();
                }

                @Override
                public void onCastError(String message) {
                    updateNotification();
                }
            };

    @Override
    public void onCreate() {
        super.onCreate();
        library = Library.get(this);
        player = Player.get(this);
        player.addListener(this);
        com.lixscn.subsonicplayer.core.dlna.DlnaController.get(this).addListener(dlnaListener);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createChannel();
        setupSession();
        // 先进入前台（startForegroundService 要求 5 秒内 startForeground），再恢复队列/自动续播，
        // 避免「服务刚被系统拉起、还没进前台就开始播」的竞态。
        startForegroundCompat();
        setupNoisyReceiver();
        // 系统（MIUI 省电）杀掉进程后用 START_STICKY 把服务拉起来时，自动接上刚才那首。
        // ★ 但若是「点歌才把服务拉起来」，此时已经有播放请求了 —— 再恢复旧队列会把新歌顶掉。
        if (player.hasActivePlayback()) {
            com.lixscn.subsonicplayer.core.PlayLog.w(TAG,
                    "服务晚于播放请求创建 → 跳过恢复旧队列/自动续播");
        } else {
            player.restoreLastQueue();
            player.autoResumeIfKilled();
        }
    }

    /**
     * 用户从最近任务里划掉 App = **关闭**：停播放、收掉前台服务。
     *
     * <p>以前这里只清「自动续播」标志，不停播放 —— 前台服务会继续放着。
     * 之前不容易被发现是因为 MIUI 省电常把进程杀掉；2026-09-20 加了电池白名单、修了内存之后
     * 服务能活下来了，就表现为「App 都关了音乐还在响」（用户反馈）。
     * 本 App 没有「关掉界面继续后台放」的承诺，划掉即停才是预期。
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (com.lixscn.subsonicplayer.core.Settings.get(this).keepPlayingOnTaskRemoved()) {
            // 用户选择了「划掉后继续播放」：保留前台服务，别停。
            com.lixscn.subsonicplayer.core.PlayLog.w(TAG,
                    "用户划掉任务 → 按设置继续后台播放（前台服务保留）");
            super.onTaskRemoved(rootIntent);
            return;
        }
        com.lixscn.subsonicplayer.core.PlayLog.w(TAG, "用户划掉任务 → 停止播放并收掉前台服务");
        player.markUserStopped();
        try {
            player.pause();
            stopForegroundCompat();
            stopSelf();
        } catch (Throwable t) {
            com.lixscn.subsonicplayer.core.PlayLog.w(TAG, "onTaskRemoved 收尾失败", t);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action != null) {
            com.lixscn.subsonicplayer.core.dlna.DlnaController dc =
                    com.lixscn.subsonicplayer.core.dlna.DlnaController.peek();
            boolean casting = dc != null && dc.isCasting();
            if (ACTION_PLAY_PAUSE.equals(action)) {
                // 推送中：通知栏/耳机键操作的是**音箱**（否则会出现「手机显示暂停、音箱却在放」）
                if (casting) {
                    if (dc.remotePlaying()) dc.pause();
                    else dc.play();
                } else if (player.isPlaying()) {
                    player.pause();
                } else {
                    player.resume();   // 焦点申请由 Player 内部完成
                }
            } else if (ACTION_NEXT.equals(action)) {
                if (casting) dc.skip(true);
                else player.next();
            } else if (ACTION_PREV.equals(action)) {
                if (casting) dc.skip(false);
                else player.previous();
            } else if (ACTION_STOP.equals(action)) {
                if (casting) {
                    // 通知栏的「停止」= 要安静，别再交回手机接着放
                    dc.stopCastingSilently();
                }
                player.pause();
                player.markUserStopped();     // 用户主动停止 → 之后冷启动不要自动续播
                stopForegroundCompat();
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        startForegroundCompat();
        updateNotification();
        // START_STICKY：被系统回收后尽量恢复（播放状态已持久化）
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // 通知栏/锁屏封面是常驻位图：系统内存紧张时先扔掉它（下次加载封面会自然补回来）
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && artwork != null) {
            artwork = null;
            PlayLog.w(TAG, "系统内存紧张（level=" + level + "）→ 释放通知栏封面位图");
        }
    }

    @Override
    public void onDestroy() {
        com.lixscn.subsonicplayer.core.dlna.DlnaController dc =                com.lixscn.subsonicplayer.core.dlna.DlnaController.peek();
        if (dc != null) dc.removeListener(dlnaListener);
        player.removeListener(this);
        btLyricsProvider.cancelAll();
        btLyricsCache.clear();
        btLyrics = null;
        if (noisyReceiver != null) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {
            }
        }
        if (session != null) {
            session.setActive(false);
            session.release();
            session = null;
        }
        super.onDestroy();
    }

    // ---------------- 通知 ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "播放控制",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private PendingIntent serviceAction(String action) {
        Intent i = new Intent(this, PlaybackService.class).setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, action.hashCode(), i, flags);
    }

    private Notification buildNotification() {
        Item cur = player.current();

        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.putExtra("openNowPlaying", true);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open, piFlags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }

        String title = cur == null ? "未在播放" : cur.title;
        String sub = cur == null ? "" : cur.subtitle;

        b.setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(sub)
                .setContentIntent(contentIntent)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(false)
                // 播放服务存续期间通知常驻（与主流音乐 App 一致）：暂停也保留，方便回控，
                // 也避免 MIUI 把可滑掉的通知当成可清理的后台进程。
                .setOnlyAlertOnce(true)
                .setOngoing(true);
        if (Build.VERSION.SDK_INT >= 31) {
            // 媒体播放前台服务：通知立即展示，减少系统延后/降级前台服务导致的清理。
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }

        if (artwork != null && cur != null && cur.id.equals(artworkSongId)) {
            b.setLargeIcon(artwork);
        }

        PendingIntent prev = serviceAction(ACTION_PREV);
        PendingIntent toggle = serviceAction(ACTION_PLAY_PAUSE);
        PendingIntent next = serviceAction(ACTION_NEXT);

        b.addAction(new Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_prev), "上一首", prev).build());
        b.addAction(new Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this,
                        player.isPlaying() ? R.drawable.ic_pause : R.drawable.ic_play), "播放/暂停", toggle).build());
        b.addAction(new Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_next), "下一首", next).build());

        Notification.MediaStyle style = new Notification.MediaStyle()
                .setShowActionsInCompactView(0, 1, 2);
        if (session != null) style.setMediaSession(session.getSessionToken());
        b.setStyle(style);

        return b.build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIFICATION_ID, buildNotification());
        } catch (Exception e) {
            Log.w(TAG, "通知更新失败: " + e.getMessage());
        }
    }

    private void startForegroundCompat() {
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            foregroundStarted = true;
        } catch (Exception e) {
            Log.w(TAG, "startForeground 失败: " + e.getMessage());
        }
    }

    private void stopForegroundCompat() {
        if (foregroundStarted) {
            try {
                stopForeground(true);
            } catch (Exception ignored) {
            }
            foregroundStarted = false;
        }
    }

    // ---------------- MediaSession ----------------

    private void setupSession() {
        session = new MediaSession(this, "SubsonicPlayer");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                player.resume();
            }

            @Override
            public void onPause() {
                player.pause();
            }

            @Override
            public void onSkipToNext() {
                player.next();
            }

            @Override
            public void onSkipToPrevious() {
                player.previous();
            }

            @Override
            public void onSeekTo(long pos) {
                player.seekTo((int) pos);
            }

            @Override
            public void onStop() {
                player.pause();
                stopForegroundCompat();
                stopSelf();
            }
        });
        session.setActive(true);
        updateSessionState();
    }

    private void updateSessionState() {
        if (session == null) return;
        Item cur = player.current();
        // 推送中：通知栏/锁屏要反映**音箱**在唱（否则手机说「暂停」、音箱却在放，状态对不上）
        com.lixscn.subsonicplayer.core.dlna.DlnaController dc =
                com.lixscn.subsonicplayer.core.dlna.DlnaController.peek();
        boolean casting = dc != null && dc.isCasting();

        String artist = cur == null ? "" : cleanText(cur.artist, "未知艺术家");
        String album = cur == null ? "" : cleanText(cur.album, "未知", "未知专辑");
        if (casting) {
            String nm = dc.device() == null ? "DLNA 设备" : dc.device().displayName();
            artist = artist.length() == 0 ? ("推送到 " + nm) : (artist + " · 推送到 " + nm);
        }

        // 蓝牙歌词：AVRCP 只认标题/艺术家/专辑三个字段。
        //   mode 1 = 歌词放「专辑」行（保留歌名，最像主流音乐 App）
        //   mode 2 = 歌词放「标题」行，歌名挪到「艺术家」行（车机只显示标题时用）
        String title = cur == null ? "" : cleanText(cur.title);
        String line = btMode == 0 ? "" : btLine;
        if (line.length() > 0) {
            if (btMode == 2) {
                artist = title.length() == 0 ? artist
                        : (artist.length() == 0 ? title : (title + " · " + artist));
                title = line;
            } else {
                album = line;
            }
        }

        // 展示用键：很多车机（尤其只读 DISPLAY_TITLE 的实现）直接用这组，
        // 必须和 TITLE 保持一致，否则会出现「车载显示的还是上一首/别的字段」。
        String displaySubtitle;
        if (btMode == 2 && line.length() > 0) {
            String songArtist = cur == null ? "" : cleanText(cur.artist, "未知艺术家");
            displaySubtitle = songArtist.length() == 0 ? (cur == null ? "" : cleanText(cur.title))
                    : (cleanText(cur.title) + " · " + songArtist);
        } else {
            displaySubtitle = artist.length() == 0 ? album
                    : (album.length() == 0 ? artist : (artist + " · " + album));
        }

        MediaMetadata md = buildMetadata(cur, title, artist, album, displaySubtitle,
                casting ? dc.durationMs() : player.durationMs());
        if (md == null) return;
        try {
            session.setMetadata(md);
        } catch (Throwable t) {
            // 封面位图会跟着 metadata 一起过 binder；个别设备上超限会让整次 setMetadata 失败，
            // 表现就是「本地在放、车载还显示上一首」。失败时去掉封面重发一次。
            PlayLog.w(TAG, "setMetadata 失败（可能封面过大），去掉封面重试", t);
            try {
                artwork = null;
                MediaMetadata retry = buildMetadata(cur, title, artist, album, displaySubtitle,
                        casting ? dc.durationMs() : player.durationMs());
                if (retry != null) session.setMetadata(retry);
            } catch (Throwable ignored) {
            }
        }

        boolean playing = casting ? dc.remotePlaying() : player.isPlaying();
        long pos = casting ? dc.positionMs() : player.positionMs();
        int state = playing ? PlaybackState.STATE_PLAYING
                : (player.current() == null ? PlaybackState.STATE_NONE : PlaybackState.STATE_PAUSED);
        PlaybackState.Builder pb = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_STOP)
                .setState(state, pos, playing ? 1f : 0f);
        session.setPlaybackState(pb.build());
    }

    /**
     * 组装 MediaSession 元数据。
     *
     * <p>只写「干净」的值：服务端脏数据里的 {@code 未知艺术家}/{@code 未知专辑} 一律不发，
     * 否则蓝牙端会出现「歌名 = 未知艺术家」这种莫名其妙的结果。
     */
    private MediaMetadata buildMetadata(Item cur, String title, String artist, String album,
                                        String displaySubtitle, long durationMs) {
        try {
            MediaMetadata.Builder md = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, displaySubtitle)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, album)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, Math.max(0, durationMs));
            if (cur != null) {
                if (cur.id != null && cur.id.length() > 0) {
                    md.putString(MediaMetadata.METADATA_KEY_MEDIA_ID, cur.id);
                }
                if (cur.artist != null && cur.artist.length() > 0) {
                    md.putString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                            cleanText(cur.artist, "未知艺术家"));
                }
                if (cur.track > 0) md.putLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER, cur.track);
                if (cur.discNumber > 0) md.putLong(MediaMetadata.METADATA_KEY_DISC_NUMBER, cur.discNumber);
                if (cur.year > 0) md.putLong(MediaMetadata.METADATA_KEY_YEAR, cur.year);
                if (cur.genre != null && cur.genre.length() > 0) {
                    md.putString(MediaMetadata.METADATA_KEY_GENRE, cur.genre);
                }
            }
            if (artwork != null && cur != null && cur.id.equals(artworkSongId)) {
                md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork);
            }
            return md.build();
        } catch (Throwable t) {
            PlayLog.w(TAG, "metadata 组装失败", t);
            return null;
        }
    }

    /** 去掉服务端占位值，返回空串而不是 null（MediaMetadata 不接受 null）。 */
    private static String cleanText(String s) {
        return cleanText(s, (String[]) null);
    }

    private static String cleanText(String s, String... placeholders) {
        if (s == null) return "";
        String v = s.trim();
        if (v.length() == 0) return "";
        if (placeholders != null) {
            for (String p : placeholders) {
                if (p != null && p.equals(v)) return "";
            }
        }
        return v;
    }

    // ---------------- 音频焦点 ----------------
    // 焦点已移交给 Player 自己持有（见 Player.acquireFocus）：直接点歌起播时 Service 可能还没创建完，
    // 放在这里会有竞态，导致「在播但没声音」。Service 只负责耳机拔出暂停等系统广播。

    private void setupNoisyReceiver() {
        noisyReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                    // 拔耳机 / 蓝牙断开都会走这里。必须留一行日志：
                    // 否则事后看 playback.log 完全分不清「用户/蓝牙把它暂停了」还是「卡死没切歌」。
                    com.lixscn.subsonicplayer.core.PlayLog.w(TAG, "音频输出断开（耳机/蓝牙 becoming-noisy）→ 暂停");
                    player.pause();
                }
            }
        };
        registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
    }

    // ---------------- Player.Listener ----------------

    @Override
    public void onTrackChanged(Item song) {
        if (song != null && !song.id.equals(artworkSongId)) {
            artwork = null;
            artworkSongId = song.id;
            loadArtwork(song);
        }
        // 换歌 → 歌词行归零，重新加载当前曲歌词（模式关闭时不联网）。
        // ★ 同一首歌的 onTrackChanged 可能触发多次（恢复队列/续播/界面刷新），
        //   不能每次清空重载，否则会重复发请求、歌词也会闪回去。
        btMode = Settings.get(this).btLyricsMode();
        metadataRefreshPending = song != null;
        String songId = song == null || song.id == null ? "" : song.id;
        if (!songId.equals(btLyricsSongId)) {
            btLine = "";
            btLineIndex = -1;
            btLyrics = null;
            btLyricsSongId = "";
            maybeLoadBtLyrics(song);
        }
        updateSessionState();
        updateNotification();
        if (song != null) {
            PlayLog.i(TAG, "MediaSession 元数据更新 song=" + song.id
                    + " title=" + cleanText(song.title)
                    + " artist=" + cleanText(song.artist, "未知艺术家")
                    + " album=" + cleanText(song.album, "未知", "未知专辑")
                    + " btMode=" + btMode + " 歌词=" + (btLyrics != null ? "已取到" : "未加载"));
        }
    }

    // ---------------- 蓝牙/车载歌词 ----------------

    /**
     * 按需加载当前曲歌词（服务端优先，服务端没有才走 LRCLIB/网易云兜底）。
     *
     * <p>只在用户把「蓝牙/车载歌词」设成非关闭时才联网；默认关闭，避免额外流量。
     * 结果按歌曲 id 缓存（最多 8 首），切歌回来不重复下载。
     */
    private void maybeLoadBtLyrics(final Item song) {
        if (song == null || btMode == 0) return;
        final String id = song.id == null ? "" : song.id;
        if (id.length() == 0) return;
        if (id.equals(btLyricsSongId)) return;      // 已加载/加载中

        Lyrics cached = btLyricsCache.get(id);
        if (cached != null) {
            btLyricsSongId = id;
            btLyrics = cached;
            btLineIndex = -1;
            btLine = "";
            applyBtLine(player.positionMs());
            updateSessionState();
            return;
        }

        btLyricsSongId = id;
        btLyrics = null;
        btLyricsProvider.cancelAll();
        final String artist = song.artist == null ? "" : song.artist;
        final String title = song.title == null ? "" : song.title;
        final int durationSec = song.durationSec;
        PlayLog.i(TAG, "开始取蓝牙歌词 song=" + id + " artist=" + artist + " title=" + title);

        new Thread(new Runnable() {
            @Override
            public void run() {
                Lyrics server = null;
                try {
                    if (library.client() != null) server = library.client().getLyricsBySongId(id);
                } catch (Throwable ignored) {
                }
                if (server == null || server.isEmpty()) {
                    try {
                        if (library.client() != null) server = library.client().getLyrics(artist, title);
                    } catch (Throwable ignored) {
                    }
                }
                final Lyrics s = (server != null && !server.isEmpty()) ? server : null;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!id.equals(btLyricsSongId)) return;   // 已经换歌
                        if (s != null) {
                            onBtLyrics(id, s);
                            return;
                        }
                        // 服务端没有 → 网络兜底（LRCLIB/网易云），回调在主线程
                        btLyricsProvider.load(null, artist, title, durationSec,
                                new LyricsProvider.Callback() {
                                    @Override
                                    public void onLyrics(Lyrics lyrics) {
                                        if (lyrics != null) onBtLyrics(id, lyrics);
                                        else PlayLog.i(TAG, "蓝牙歌词未命中 song=" + id);
                                    }
                                });
                    }
                });
            }
        }, "bt-lyrics").start();
    }

    private void onBtLyrics(String songId, Lyrics lyrics) {
        if (!songId.equals(btLyricsSongId) || btMode == 0) return;
        btLyricsCache.put(songId, lyrics);
        if (btLyricsCache.size() > 8) btLyricsCache.clear();
        btLyrics = lyrics;
        btLineIndex = -1;
        btLine = "";
        boolean changed = applyBtLine(player.positionMs());
        PlayLog.i(TAG, "蓝牙歌词就绪 song=" + songId + " 同步行数="
                + (lyrics.lines == null ? 0 : lyrics.lines.size()));
        if (changed) updateSessionState();
    }

    /**
     * 按当前播放位置算出应显示的歌词行。
     *
     * @return 是否发生变化（true 时调用方需要重发 metadata）
     */
    private boolean applyBtLine(int positionMs) {
        if (btMode == 0) return false;
        Lyrics l = btLyrics;
        if (l == null || !l.isSynced()) return false;
        int idx = l.indexAt(positionMs / 1000.0);
        if (idx < 0 || idx >= l.lines.size()) return false;
        String text = l.lines.get(idx).text;
        text = text == null ? "" : text.trim();
        // 间奏/空行：保留上一行，别让车载屏闪成空白
        if (text.length() == 0) return false;
        // 歌词开头常带「作词/作曲/监制/出品」等制作名单，车上显示这些很怪，直接跳过
        if (isCreditLine(text)) return false;
        if (idx == btLineIndex && text.equals(btLine)) return false;
        btLineIndex = idx;
        btLine = text.length() > 80 ? text.substring(0, 80) : text;   // AVRCP 字段有长度上限
        PlayLog.i(TAG, "蓝牙歌词行 idx=" + idx + " text=" + btLine);
        return true;
    }

    /** 歌词开头的制作名单前缀（LRC 里很常见，车机上没意义）。 */
    private static final String[] CREDIT_PREFIXES = {
            "作词", "作曲", "编曲", "制作", "监制", "出品", "发行", "统筹", "企划",
            "词：", "曲：", "词:", "曲:", "录音", "混音", "母带", "和声", "合声",
            "吉他", "贝斯", "鼓：", "鼓:", "弦乐", "文案", "原唱", "翻唱", "OP：", "SP："
    };

    private static boolean isCreditLine(String text) {
        for (String p : CREDIT_PREFIXES) {
            if (text.startsWith(p)) return true;
        }
        return false;
    }

    /** 设置页切模式后不用等换歌，下一拍就生效。 */
    private void syncBtMode() {        int mode = Settings.get(this).btLyricsMode();
        if (mode == btMode) return;
        btMode = mode;
        btLine = "";
        btLineIndex = -1;
        btLyrics = null;
        btLyricsSongId = "";
        PlayLog.i(TAG, "蓝牙歌词模式切换 → " + mode);
        maybeLoadBtLyrics(player.current());
        updateSessionState();
    }

    @Override
    public void onProgress(boolean playing, int positionMs, int durationMs) {
        // 设置页改了「蓝牙/车载歌词」→ 2 秒内生效（不必等换歌）
        if (++btModeCheckTicks >= 4) {
            btModeCheckTicks = 0;
            syncBtMode();
        }
        // AVRCP 没有歌词字段：把当前歌词行塞进标题/专辑，随播放位置滚动。
        // 只在「行真正变了」时才重发 metadata（一首歌大约几分钟，几十次 binder）。
        if (btMode != 0 && applyBtLine(positionMs)) {
            updateSessionState();
        }
        // ★ MediaSession 的 setPlaybackState / setMetadata 每次都是一次 binder 调用（会惊动 system_server）。
        //   原来跟着 500ms 心跳做**全量重建**（metadata + state = 2 次 binder/500ms）。
        //   现在：状态没变且距上次不足 1 秒就跳过；metadata 只在曲目/推送状态真正变化时才重建
        //   （见 onTrackChanged / onCastChanged 里的 updateSessionState）。
        long now = android.os.SystemClock.elapsedRealtime();
        boolean wasSessionPlaying = lastSessionPlaying;
        if (playing != lastSessionPlaying || now - lastSessionAt >= 1000) {
            lastSessionPlaying = playing;
            lastSessionAt = now;
            updateSessionProgress(playing, positionMs);
        }
        // 切歌时 notifyTrack 先于建流完成触发，当时 player.isPlaying() 仍是 false，
        // 蓝牙栈收到的是 PAUSED 状态的元数据。部分车机/音箱只在 PLAYING 状态下读取标题，
        // 所以真正出声后要再把当前标题、歌手、真实时长重发一次。
        if (playing && player.isPlaying() && (metadataRefreshPending || !wasSessionPlaying)) {
            metadataRefreshPending = false;
            Item cur = player.current();
            updateSessionState();
            if (cur != null) {
                PlayLog.i(TAG, "播放已开始 → 重发 MediaSession 元数据 song=" + cur.id
                        + " title=" + cleanText(cur.title)
                        + " dur=" + player.durationMs());
            }
        }
        // 播放状态切换时刷新通知（按钮图标需要变）
        if (playing != lastPlaying) {
            lastPlaying = playing;
            updateNotification();
        }
        if (!playing && positionMs == 0) {
            // 队列结束/停止
            updateNotification();
        }
    }

    /** 只推位置与状态，不重建 metadata（省一次 binder 与一次对象分配） */
    private void updateSessionProgress(boolean playing, long positionMs) {
        if (session == null) return;
        com.lixscn.subsonicplayer.core.dlna.DlnaController dc =
                com.lixscn.subsonicplayer.core.dlna.DlnaController.peek();
        boolean casting = dc != null && dc.isCasting();
        boolean p = casting ? dc.remotePlaying() : playing;
        long pos = casting ? dc.positionMs() : positionMs;
        int state = p ? PlaybackState.STATE_PLAYING
                : (player.current() == null ? PlaybackState.STATE_NONE : PlaybackState.STATE_PAUSED);
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_STOP)
                .setState(state, pos, p ? 1f : 0f)
                .build());
    }

    private boolean lastPlaying;
    private boolean lastSessionPlaying;
    private long lastSessionAt;
    private int btModeCheckTicks;

    @Override
    public void onQueueChanged() {
        updateNotification();
    }

    @Override
    public void onModeChanged(int mode) {
    }

    @Override
    public void onPlaybackError(String message) {
        updateNotification();
    }

    /** 异步取封面用于通知栏/锁屏 */
    private void loadArtwork(final Item song) {
        if (song.coverArt == null || song.coverArt.length() == 0) return;
        final String url = library.coverUrl(song.coverArt, 320);
        if (url.length() == 0) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] data = Http.getBytes(url, 15000);
                    final Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
                    if (bmp != null) {
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                artwork = bmp;
                                updateSessionState();
                                updateNotification();
                            }
                        });
                    }
                } catch (Exception ignored) {
                }
            }
        }, "artwork-load").start();
    }
}
