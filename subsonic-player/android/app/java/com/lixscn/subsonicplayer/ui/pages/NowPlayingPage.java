package com.lixscn.subsonicplayer.ui.pages;

import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import com.lixscn.subsonicplayer.R;
import com.lixscn.subsonicplayer.core.Item;
import com.lixscn.subsonicplayer.core.Library;
import com.lixscn.subsonicplayer.core.Lyrics;
import com.lixscn.subsonicplayer.core.LyricsProvider;
import com.lixscn.subsonicplayer.core.SubsonicClient;
import com.lixscn.subsonicplayer.player.Player;
import com.lixscn.subsonicplayer.ui.CircleCover;
import com.lixscn.subsonicplayer.ui.CoverLoader;
import com.lixscn.subsonicplayer.ui.Menus;
import com.lixscn.subsonicplayer.ui.Page;
import com.lixscn.subsonicplayer.ui.Theme;
import com.lixscn.subsonicplayer.ui.Ui;

import java.util.ArrayList;
import java.util.List;

/**
 * 全屏「正在播放」页（竖屏手机）。
 *
 * <p>结构自上而下：收起按钮 + 标题 / 大封面 / 歌名·艺术家·专辑 / 进度条（可拖动定位）
 * / 播放控制（上一首·播放暂停·下一首 + 模式·收藏·音量）/ 下半区**整块留给歌词**。
 *
 * <p>歌词做卡拉 OK 滚动：当前行 accent 色 + 加粗放大，前后行按距离渐隐，
 * 行变化时把该行平滑滚动到可视区中间（不重建视图，只改已有 TextView 的属性）。
 * 歌词来源三级：服务端 getLyricsBySongId（OpenSubsonic）→ 服务端 getLyrics →
 * {@link LyricsProvider} 的网络兜底（LRCLIB / 网易云），全部在后台线程取，
 * 主线程回调，切歌用自增 token 丢弃过期结果。
 *
 * <p>播放队列已独立成页（见 {@link QueuePage}，入口在本页顶部工具栏的队列按钮），
 * 因此这里不再有「歌词 / 队列」Tab 与内嵌队列列表。
 *
 * <p>只使用 Android Framework + Java 8，全部程序化建 View，零第三方依赖。
 */
public class NowPlayingPage extends Page {

    /** 本页就是全屏播放界面：隐藏外壳的迷你播放条与底部主导航，把高度全部留给歌词。 */
    @Override
    public boolean showMiniPlayer() {
        return false;
    }

    @Override
    public boolean showBottomNav() {
        return false;
    }

    // ---------------- 常量 ----------------

    /** 向服务端请求封面的尺寸参数 */
    private static final int COVER_REQUEST_SIZE = 640;

    /** 当前行 / 普通行的歌词字号（sp） */
    private static final float LYRIC_SIZE_ACTIVE = 19f;
    private static final float LYRIC_SIZE_NORMAL = 16f;

    // ---------------- 视图 ----------------

    private CircleCover cover;
    private TextView titleView;
    private TextView artistView;
    private TextView albumView;
    /** 「本地」标志：这首已有完整缓存，重播零流量 */
    private TextView localBadge;
    /** 「推送到 XXX」提示（DLNA 推送进行中才显示） */
    private TextView castStatus;
    /** 顶栏的推送图标（推送中就染成强调色） */
    private ImageView castIcon;

    private SeekBar seekBar;
    private TextView posText;
    private TextView durText;
    /** 正在拖动进度条：期间进度与位置文本不跟随播放刷新 */
    private boolean dragging;

    private ImageView playBtn;
    private ImageView modeBtn;
    private ImageView starBtn;
    /** 上一次设置的播放按钮图标，避免每 500ms 重复 setImageResource */
    private int playIconRes;

    private View lyricsPane;
    /** 毛玻璃底图（专辑/歌手相片，低透明度铺满） */
    private ImageView bgArt;

    private ScrollView lyricsScroll;
    private LinearLayout lyricsBox;
    private final List<TextView> lineViews = new ArrayList<TextView>();

    // ---------------- 歌词状态 ----------------

    private final LyricsProvider lyricsProvider = new LyricsProvider();
    /** 当前渲染的歌词（可能是同步歌词或纯文本） */
    private Lyrics lyrics;
    /** 当前高亮行，-1 = 未开始 / 无同步歌词 */
    private int currentLine = -1;
    /** 切歌令牌：回调回来时对不上就丢弃，避免旧歌歌词覆盖新歌 */
    private int lyricsToken;
    /** 已经加载（或正在加载）歌词的歌曲 id，避免重复请求 */
    private String lyricsSongId = "";

    /** 监听器：Player 的回调都在主线程 */
    private final Player.Listener listener = new Player.Listener() {
        @Override
        public void onTrackChanged(Item song) {
            if (cover == null) return;
            syncTrack();
        }

        @Override
        public void onProgress(boolean playing, int positionMs, int durationMs) {
            if (cover == null) return;
            if (casting()) {
                // 推送中：进度/按钮以**音箱**为准（本地播放已暂停）
                com.lixscn.subsonicplayer.core.dlna.DlnaController d = dlna();
                updatePlayIcon(d.remotePlaying());
                updateProgress((int) d.positionMs(), (int) d.durationMs());
                updateLyricHighlight((int) d.positionMs());
                if (seekBar != null) seekBar.setSecondaryProgress(0);
                return;
            }
            updatePlayIcon(playing);
            updateProgress(positionMs, durationMs);
            updateLyricHighlight(positionMs);
            // 进度条的「浅色二级段」= 这首已经缓存到哪（边播边存进度）。
            // cachePercent 返回 -1 表示这首没在缓存 → 必须归零，否则上一首的缓存段会留在新歌上。
            Item cur = player.current();
            int cp = (cur == null) ? -1 : player.cachePercent(cur.id);
            if (seekBar != null) {
                seekBar.setSecondaryProgress(cp > 0 ? (int) (seekBar.getMax() * (cp / 100.0)) : 0);
            }
        }

        @Override
        public void onQueueChanged() {
            // 队列已独立成页（顶部工具栏的队列入口），本页不再显示队列
        }

        @Override
        public void onModeChanged(int mode) {
            if (modeBtn == null) return;
            updateModeIcon();
        }

        @Override
        public void onPlaybackError(String message) {
            act.toast(message);
        }
    };

    /** DLNA 推送状态（远端进度/状态/设备变化） */
    private final com.lixscn.subsonicplayer.core.dlna.DlnaController.Listener dlnaListener =
            new com.lixscn.subsonicplayer.core.dlna.DlnaController.Listener() {
                @Override
                public void onCastChanged() {
                    if (cover == null) return;
                    com.lixscn.subsonicplayer.core.dlna.DlnaController d = dlna();
                    if (d != null && d.isCasting()) {
                        // 推送中：进度/按钮以**音箱**为准（本地播放已暂停）
                        updatePlayIcon(d.remotePlaying());
                        updateProgress((int) d.positionMs(), (int) d.durationMs());
                        updateLyricHighlight((int) d.positionMs());
                        if (seekBar != null) seekBar.setSecondaryProgress(0);
                    } else {
                        // 推送结束（主动停止 / 设备掉线 / 队列到头）→ 按钮与进度必须回到**本地**播放器的状态。
                        // 少了这一步就会停在音箱最后一帧：本地明明没在播，播放键却显示成暂停图标
                        // （真机反馈「连接 DLNA 后播放按键状态不对」）。
                        updatePlayIcon(player.isPlaying());
                        updateProgress(player.positionMs(), player.durationMs());
                        updateLyricHighlight(player.positionMs());
                        if (seekBar != null) seekBar.setSecondaryProgress(0);
                    }
                    syncCastUi();
                }

                @Override
                public void onCastError(String message) {
                    if (act != null) act.toast(message);
                }
            };

    private com.lixscn.subsonicplayer.core.dlna.DlnaController dlna() {
        return com.lixscn.subsonicplayer.core.dlna.DlnaController.peek();
    }

    /** 是否正在推送到 DLNA 设备（推送时播放/暂停/切歌/进度都归音箱管） */
    private boolean casting() {
        com.lixscn.subsonicplayer.core.dlna.DlnaController d = dlna();
        return d != null && d.isCasting();
    }

    /** 刷新「推送到 XXX」提示与顶栏图标 */
    private void syncCastUi() {
        com.lixscn.subsonicplayer.core.dlna.DlnaController d = dlna();
        boolean on = d != null && d.isCasting();
        if (castStatus != null) {
            if (on) {
                String nm = d.device() == null ? "DLNA 设备" : d.device().displayName();
                castStatus.setText("推送到 " + nm);
                castStatus.setVisibility(View.VISIBLE);
            } else {
                castStatus.setVisibility(View.GONE);
            }
        }
        if (castIcon != null && act != null) {
            Theme.Colors c = Ui.colors(act);
            castIcon.setColorFilter(on ? c.accent : c.textDim);
        }
    }

    /**
     * 「推送到 DLNA 设备」：扫 5 秒 → 列出设备 → 选中即把**当前这首**推过去。
     * 推送中播放页的播放/暂停/上一首/下一首/进度都直接操作音箱（本地播放会先暂停）。
     *
     * <p>要点：**搜不到设备时也必须能停推送** —— 「正在推送」那一行永远画在最上面。
     * 否则音箱一断电/换网，用户就被卡在「正在推送」里出不来（真机反馈过）。
     */
    private void showCastDialog() {
        final com.lixscn.subsonicplayer.core.dlna.DlnaController dc =
                com.lixscn.subsonicplayer.core.dlna.DlnaController.get(act);
        final Theme.Colors c = Ui.colors(act);

        final LinearLayout box = Ui.column(act);
        box.setPadding(Ui.dp(act, 6), Ui.dp(act, 4), Ui.dp(act, 6), Ui.dp(act, 2));
        final TextView status = Ui.text(act, "", 12.5f, c.textFaint);
        status.setPadding(Ui.dp(act, 14), Ui.dp(act, 8), Ui.dp(act, 14), Ui.dp(act, 10));
        box.addView(status, Ui.lpMatchWrap());
        final LinearLayout list = Ui.column(act);
        box.addView(list, Ui.lpMatchWrap());

        final android.app.AlertDialog dlg = Ui.dialog(act)
                .setTitle("推送到 DLNA 设备")
                .setView(box)
                .setNegativeButton("关闭", null)
                .setNeutralButton("重新搜索", null)
                .create();
        dlg.show();
        // 弹窗底板也跟主题走（平台对话框只有深/浅两套，跟我们的 6 套主题色不一致）
        try {
            dlg.getWindow().setBackgroundDrawable(Ui.rect(c.surface, Ui.dp(act, 16)));
        } catch (Throwable ignored) {
        }

        final Runnable[] rescan = new Runnable[1];
        // 推送状态变化时（从本对话框里推上去了、或设备掉线自动停了）列表要跟着重画 ——
        // 否则会出现「明明在推送，对话框里却没有那台设备/没有停止按钮」（真机反馈状态对不上）
        final java.util.List<com.lixscn.subsonicplayer.core.dlna.DlnaDevice> lastDevices =
                new java.util.ArrayList<com.lixscn.subsonicplayer.core.dlna.DlnaDevice>();
        final String[] lastError = new String[]{null};
        final com.lixscn.subsonicplayer.core.dlna.DlnaController.Listener dlgListener =
                new com.lixscn.subsonicplayer.core.dlna.DlnaController.Listener() {
                    @Override
                    public void onCastChanged() {
                        if (act == null) return;
                        fillCastList(dc, c, list, status, lastDevices, lastError[0]);
                    }

                    @Override
                    public void onCastError(String message) {
                    }
                };
        dc.addListener(dlgListener);
        dlg.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface d) {
                dc.removeListener(dlgListener);
            }
        });

        rescan[0] = new Runnable() {
            @Override
            public void run() {
                if (act == null) return;
                status.setText("正在搜索局域网里的 DLNA 设备…（音箱/功放要和手机连同一个 Wi-Fi）");
                list.removeAllViews();
                lastDevices.clear();
                lastError[0] = null;
                fillCastList(dc, c, list, status, null, null);   // 先只画「正在推送」那一行
                dc.scan(5000, new com.lixscn.subsonicplayer.core.dlna.DlnaDiscovery.Callback() {
                    @Override
                    public void onDone(java.util.List<com.lixscn.subsonicplayer.core.dlna.DlnaDevice> devices,
                                       String error) {
                        if (act == null) return;
                        lastDevices.clear();
                        if (devices != null) lastDevices.addAll(devices);
                        lastError[0] = error;
                        fillCastList(dc, c, list, status, lastDevices, error);
                    }
                });
            }
        };
        dlg.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)
                .setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        rescan[0].run();
                    }
                });
        rescan[0].run();
    }

    /** 画设备列表：正在推送的那台（带「停止推送」） + 搜到的设备 + 空结果提示 */
    private void fillCastList(final com.lixscn.subsonicplayer.core.dlna.DlnaController dc,
                              final Theme.Colors c, final LinearLayout list, final TextView status,
                              final java.util.List<com.lixscn.subsonicplayer.core.dlna.DlnaDevice> devices,
                              final String error) {
        list.removeAllViews();

        // 1) 正在推送的设备：永远第一行、永远能停（这是「搜不到就退不出来」那个坑的解药）
        if (dc.isCasting() && dc.device() != null) {
            final com.lixscn.subsonicplayer.core.dlna.DlnaDevice cur = dc.device();
            list.addView(castRow(c, cur.displayName(),
                    dc.remotePlaying() ? "正在推送 · 播放中" : "正在推送 · 已暂停",
                    true, "停止推送", new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dc.stopCasting(true);
                            syncCastUi();
                            act.toast("已停止推送");
                            status.setText("已停止推送。要重新推送，点下面任意一台设备。");
                            fillCastList(dc, c, list, status, devices, error);
                        }
                    }));
        }

        if (devices == null) return;        // 还在搜，先把上面那行显示出来

        // 2) 搜到的设备
        int n = 0;
        for (final com.lixscn.subsonicplayer.core.dlna.DlnaDevice d : devices) {
            if (dc.isCasting() && dc.device() != null && dc.device().sameAs(d)) continue;  // 已在上面的行里
            StringBuilder sub = new StringBuilder();
            if (d.model != null && d.model.length() > 0) sub.append(d.model);
            if (d.host != null && d.host.length() > 0) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(d.host);
            }
            list.addView(castRow(c, d.displayName(), sub.toString(), false, null,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            connectAndCast(d);
                        }
                    }));
            n++;
        }

        // 3) 状态行 + （搜不到时的）提示。提示放在设备行**下面**，上面那台「正在推送」才是主角
        if (n == 0) {
            status.setText(dc.isCasting() ? "没搜到其他设备（当前这台还在用）" : "没搜到 DLNA 设备");
            TextView hint = Ui.text(act, emptyCastHint(error), 11.5f, c.textFaint);
            hint.setPadding(Ui.dp(act, 6), Ui.dp(act, 12), Ui.dp(act, 6), Ui.dp(act, 4));
            list.addView(hint, Ui.lpMatchWrap());
        } else {
            status.setText("发现 " + n + " 台设备，点一下就能推过去");
        }
    }

    private static String emptyCastHint(String error) {
        StringBuilder s = new StringBuilder();
        s.append("· 音箱/功放要和手机连同一个 Wi-Fi；\n")
                .append("· 有些设备待机时不响应发现，先叫醒它；\n")
                .append("· 需要设备支持 UPnP/DLNA 的 MediaRenderer（Sonos、WiiM、多数网络功放都行）。");
        if (error != null && error.length() > 0) s.append("\n· 扫描异常：").append(error);
        return s.toString();
    }

    /** 一行设备：圆角卡片（跟随主题底色 + 描边）+ cast 图标 + 名称/副标题 + 右侧「停止推送」或 › */
    private View castRow(Theme.Colors c, String title, String sub, boolean active,
                         String actionText, View.OnClickListener onClick) {
        LinearLayout row = Ui.row(act);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(act, 12), Ui.dp(act, 12), Ui.dp(act, 12), Ui.dp(act, 12));
        // 卡片底色用主题的 surfaceAlt，再配一圈描边：这样在深色/浅色/彩色主题的弹窗上都分得清
        row.setBackground(Ui.rect(c.surfaceAlt, Ui.dp(act, 12),
                active ? c.accent : c.border, Ui.dp(act, 1)));

        row.addView(Ui.icon(act, R.drawable.ic_cast, 20, active ? c.accent : c.textDim),
                Ui.lp(Ui.dp(act, 24), Ui.dp(act, 24)));

        LinearLayout col = Ui.column(act);
        LinearLayout.LayoutParams clp = Ui.lpWeight(1);
        clp.leftMargin = Ui.dp(act, 12);
        col.addView(Ui.text(act, title, 15f, active ? c.accent : c.text), Ui.lpMatchWrap());
        TextView t2 = Ui.text(act, sub == null ? "" : sub, 11.5f, c.textFaint);
        if (sub == null || sub.length() == 0) t2.setVisibility(View.GONE);
        col.addView(t2, Ui.lpMatchWrap());
        row.addView(col, clp);

        if (actionText != null) {
            TextView stop = Ui.text(act, actionText, 13f, c.danger);
            stop.setPadding(Ui.dp(act, 10), Ui.dp(act, 6), Ui.dp(act, 6), Ui.dp(act, 6));
            row.addView(stop);
        } else {
            row.addView(Ui.icon(act, R.drawable.ic_chevron, 16, c.textFaint),
                    Ui.lp(Ui.dp(act, 20), Ui.dp(act, 20)));
        }
        if (onClick != null) {
            row.setOnClickListener(onClick);
            Ui.tappable(row, act, c.text, 12f);
        }

        LinearLayout.LayoutParams lp = Ui.lpMatchWrap();
        lp.topMargin = Ui.dp(act, 6);
        row.setLayoutParams(lp);
        return row;
    }

    /** 连接某台设备 + 把当前这首推过去 */
    private void connectAndCast(final com.lixscn.subsonicplayer.core.dlna.DlnaDevice dev) {
        final com.lixscn.subsonicplayer.core.dlna.DlnaController dc =
                com.lixscn.subsonicplayer.core.dlna.DlnaController.get(act);
        act.toast("正在连接 " + dev.displayName() + "…");
        dc.connect(dev, new com.lixscn.subsonicplayer.core.Library.Done<Boolean>() {
            @Override
            public void ok(Boolean value) {
                final Item cur = player.current();
                if (cur == null) {
                    act.toast("还没有播放内容，先点一首歌");
                    return;
                }
                dc.cast(cur, new com.lixscn.subsonicplayer.core.Library.Done<Boolean>() {
                    @Override
                    public void ok(Boolean v) {
                        syncCastUi();
                        act.toast("已推送到 " + dev.displayName());
                    }

                    @Override
                    public void fail(String message) {
                        act.toast("推送失败：" + message);
                    }
                });
            }

            @Override
            public void fail(String message) {
                act.toast("连接失败：" + message);
            }
        });
    }


    protected View build() {
        final Theme.Colors c = Ui.colors(act);

        // 防御：万一 build 被重复调用，先摘掉旧注册（正常路径由 onDestroy 摘）
        player.removeListener(listener);
        player.addListener(listener);
        com.lixscn.subsonicplayer.core.dlna.DlnaController dc =
                com.lixscn.subsonicplayer.core.dlna.DlnaController.get(act);
        dc.removeListener(dlnaListener);
        dc.addListener(dlnaListener);

        LinearLayout root = Ui.column(act);
        // 毛玻璃底图：外层 FrameLayout 放专辑/歌手相片（低透明 + 深色蒙层），内容叠在上面。
        // 相片用「服务端 120px 小图 → 客户端拉大」实现柔化：零依赖、无 RenderScript、开销极低。
        root.setBackgroundColor(0x00000000);
        final FrameLayout artWrap = new FrameLayout(act);
        artWrap.setBackgroundColor(c.bg);
        bgArt = new ImageView(act);
        bgArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bgArt.setAlpha(0.5f);
        artWrap.addView(bgArt, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View scrim = new View(act);
        scrim.setBackgroundColor(Ui.alpha(c.bg, 0.52f));
        artWrap.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        artWrap.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(buildHeader(c), Ui.lpMatchWrap());
        root.addView(buildCoverAndTitle(c), Ui.lpMatchWrap());
        root.addView(buildProgress(c), Ui.lpMatchWrap());
        root.addView(buildControls(c), Ui.lpMatchWrap());
        // 队列已独立成页，本页下半区只放歌词，空间全给歌词
        View lyricsArea = buildLyricsArea(c);
        lyricsArea.setMinimumHeight(Ui.dp(act, 150));
        root.addView(lyricsArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 初始状态：曲目 / 进度 / 模式 / 歌词
        syncTrack();
        updatePlayIcon(player.isPlaying());
        updateProgress(player.positionMs(), player.durationMs());
        updateModeIcon();
        return artWrap;
    }

    @Override
    public void onResume() {
        if (cover == null) return;
        syncTrack();
        updatePlayIcon(player.isPlaying());
        updateProgress(player.positionMs(), player.durationMs());
        updateModeIcon();
    }

    @Override
    public void onDestroy() {
        player.removeListener(listener);
        com.lixscn.subsonicplayer.core.dlna.DlnaController dc = dlna();
        if (dc != null) dc.removeListener(dlnaListener);
        lyricsProvider.cancelAll();
    }

    // ---------------- 上半区：顶部 / 封面 / 文本 ----------------

    /** 收起按钮 + 居中标题 + 更多 */
    private View buildHeader(Theme.Colors c) {
        LinearLayout head = Ui.row(act);
        head.setPadding(Ui.dp(act, 6), Ui.dp(act, 4), Ui.dp(act, 6), 0);

        FrameLayout collapse = new FrameLayout(act);
        LinearLayout.LayoutParams clp = Ui.lp(Ui.dp(act, 44), Ui.dp(act, 44));
        collapse.setLayoutParams(clp);
        ImageView chevron = createIcon(R.drawable.ic_chevron, 22, c.text);
        chevron.setRotation(90f); // ic_chevron 朝右 → 旋转 90° 变「收起」的向下箭头
        collapse.addView(chevron);
        collapse.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                act.pop();
            }
        });
        Ui.tappable(collapse, act, c.text);
        head.addView(collapse);

        TextView label = Ui.text(act, "正在播放", 12.5f, c.textFaint);
        label.setGravity(Gravity.CENTER);
        head.addView(label, Ui.lpWeight(1));

        // DLNA 推送：选设备 / 停止推送
        FrameLayout castBtn = new FrameLayout(act);
        castBtn.setLayoutParams(Ui.lp(Ui.dp(act, 44), Ui.dp(act, 44)));
        castIcon = createIcon(R.drawable.ic_cast, 20, c.textDim);
        castBtn.addView(castIcon);
        castBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showCastDialog();
            }
        });
        Ui.tappable(castBtn, act, c.textDim);
        head.addView(castBtn);

        // 队列入口：本页下半区的队列区受屏幕高度限制只能当预览，这里给一个明确入口打开全屏队列
        FrameLayout queueBtn = new FrameLayout(act);
        queueBtn.setLayoutParams(Ui.lp(Ui.dp(act, 44), Ui.dp(act, 44)));
        queueBtn.addView(createIcon(R.drawable.ic_queue, 20, c.textDim));
        queueBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                act.push(com.lixscn.subsonicplayer.ui.Pages.queue(act));
            }
        });
        Ui.tappable(queueBtn, act, c.textDim);
        head.addView(queueBtn);

        FrameLayout more = new FrameLayout(act);
        more.setLayoutParams(Ui.lp(Ui.dp(act, 44), Ui.dp(act, 44)));
        more.addView(createIcon(R.drawable.ic_more, 20, c.textDim));
        more.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Item cur = player.current();
                if (cur == null) {
                    act.toast("还没有播放内容");
                    return;
                }
                Menus.song(act, cur);
            }
        });
        Ui.tappable(more, act, c.textDim);
        head.addView(more);
        return head;
    }

    /** 大封面 + 歌名 + 艺术家 + 专辑 */
    private View buildCoverAndTitle(Theme.Colors c) {
        LinearLayout box = Ui.column(act);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(0, Ui.dp(act, 6), 0, Ui.dp(act, 4));

        // 封面：屏幕宽度的 60%，同时不超过屏高的 28%。
        // 竖屏手机上高度很紧张：封面必须给下面的歌词/队列区留出足够空间（否则下半区被挤成一条缝）。
        int screenW = act.getResources().getDisplayMetrics().widthPixels;
        int screenH = act.getResources().getDisplayMetrics().heightPixels;
        int side = Math.max(Ui.dp(act, 120), Math.min((int) (screenW * 0.60f), (int) (screenH * 0.28f)));

        cover = new CircleCover(act);
        cover.setCornerRadius(Ui.dp(act, 16));
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackground(Ui.rect(c.surfaceAlt, Ui.dp(act, 16)));
        box.addView(cover, Ui.lp(side, side));

        titleView = Ui.bold(act, "", 20, c.text);
        titleView.setGravity(Gravity.CENTER);
        titleView.setMaxLines(2);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setLineSpacing(Ui.dp(act, 2), 1f);
        LinearLayout.LayoutParams tlp = Ui.lpMatchWrap();
        tlp.topMargin = Ui.dp(act, 14);
        tlp.leftMargin = Ui.dp(act, 20);
        tlp.rightMargin = Ui.dp(act, 20);
        box.addView(titleView, tlp);

        artistView = Ui.text(act, "", 14, c.textDim);
        artistView.setGravity(Gravity.CENTER);
        Ui.ellipsize(artistView);
        artistView.setPadding(Ui.dp(act, 10), Ui.dp(act, 7), Ui.dp(act, 10), Ui.dp(act, 5));
        artistView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Item cur = player.current();
                if (cur == null) return;
                act.openArtist(cur.artistId, cur.artist);
            }
        });
        Ui.tappable(artistView, act, c.textDim);
        box.addView(artistView);

        albumView = Ui.text(act, "", 12.5f, c.textFaint);
        albumView.setGravity(Gravity.CENTER);
        Ui.ellipsize(albumView);
        albumView.setPadding(Ui.dp(act, 10), Ui.dp(act, 4), Ui.dp(act, 10), Ui.dp(act, 4));
        albumView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Item cur = player.current();
                if (cur == null) return;
                act.openAlbum(cur.albumId);
            }
        });
        Ui.tappable(albumView, act, c.textFaint);
        box.addView(albumView);

        // 「本地」标志（已缓存整首）：居中放在专辑下面，没有缓存时完全不占位
        localBadge = com.lixscn.subsonicplayer.ui.ItemAdapter.localBadge(act, c);
        localBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams blp = Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = Ui.dp(act, 2);
        box.addView(localBadge, blp);

        // DLNA 推送提示（推送中才显示）
        castStatus = Ui.text(act, "", 11.5f, c.accent);
        castStatus.setVisibility(View.GONE);
        LinearLayout.LayoutParams cslp = Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cslp.topMargin = Ui.dp(act, 4);
        box.addView(castStatus, cslp);

        return box;
    }

    // ---------------- 进度条 ----------------

    private View buildProgress(Theme.Colors c) {
        LinearLayout box = Ui.column(act);
        box.setPadding(Ui.dp(act, 14), Ui.dp(act, 2), Ui.dp(act, 14), 0);

        seekBar = new SeekBar(act);
        seekBar.setMax(1);
        try {
            seekBar.setProgressTintList(ColorStateList.valueOf(c.accent));
            seekBar.setProgressBackgroundTintList(ColorStateList.valueOf(c.border));
            seekBar.setThumbTintList(ColorStateList.valueOf(c.accent));
            // 缓存二级段：强调色的淡色（系统默认灰与这套配色不搭）
            seekBar.setSecondaryProgressTintList(
                    ColorStateList.valueOf(Ui.alpha(c.accent, 0.35f)));
        } catch (Throwable ignored) {
            // 极老的 ROM 上 tint 不可用，退回系统默认外观
        }
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                // 拖动时只更新位置文本，不跟随播放进度
                if (fromUser) posText.setText(SubsonicClient.fmtPos(progress / 1000));
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                dragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                dragging = false;
                if (casting()) dlna().seek(sb.getProgress());   // 推送中：定位的是音箱
                else player.seekTo(sb.getProgress());
            }
        });
        box.addView(seekBar, Ui.lpMatchWrap());

        LinearLayout times = Ui.row(act);
        times.setPadding(Ui.dp(act, 4), 0, Ui.dp(act, 4), 0);
        posText = Ui.text(act, "0:00", 11.5f, c.textDim);
        durText = Ui.text(act, "0:00", 11.5f, c.textFaint);
        times.addView(posText, Ui.lpWeight(1));
        times.addView(durText);
        box.addView(times, Ui.lpMatchWrap());
        return box;
    }

    // ---------------- 播放控制 ----------------

    private View buildControls(Theme.Colors c) {
        LinearLayout box = Ui.column(act);
        box.setPadding(0, Ui.dp(act, 2), 0, Ui.dp(act, 2));

        // 主控制行：上一首 / 播放暂停 / 下一首
        LinearLayout main = Ui.row(act);
        main.setGravity(Gravity.CENTER);
        main.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 4));

        FrameLayout prev = createBox(52);
        prev.addView(createIcon(R.drawable.ic_prev, 28, c.text));
        prev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (casting()) dlna().skip(false);   // 推送中：切的是音箱那一首
                else player.previous();
            }
        });
        Ui.tappable(prev, act, c.text);
        LinearLayout.LayoutParams prevLp = Ui.lp(Ui.dp(act, 52), Ui.dp(act, 52));
        prevLp.rightMargin = Ui.dp(act, 10);
        main.addView(prev, prevLp);

        FrameLayout play = createBox(70);
        play.setBackground(Ui.circle(c.accent));
        playBtn = createIcon(R.drawable.ic_play, 32, c.accentText);
        playIconRes = R.drawable.ic_play;
        play.addView(playBtn);
        play.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (casting()) {
                    if (dlna().remotePlaying()) dlna().pause();
                    else dlna().play();
                } else {
                    player.toggle();
                }
            }
        });
        Ui.tappable(play, act, c.accentText);
        main.addView(play, Ui.lp(Ui.dp(act, 70), Ui.dp(act, 70)));

        FrameLayout next = createBox(52);
        next.addView(createIcon(R.drawable.ic_next, 28, c.text));
        next.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (casting()) dlna().skip(true);     // 推送中：切的是音箱那一首
                else player.next();
            }
        });
        Ui.tappable(next, act, c.text);
        LinearLayout.LayoutParams nextLp = Ui.lp(Ui.dp(act, 52), Ui.dp(act, 52));
        nextLp.leftMargin = Ui.dp(act, 10);
        main.addView(next, nextLp);
        box.addView(main, Ui.lpMatchWrap());

        // 次要控制行：播放模式 / 收藏 / 音量
        LinearLayout sec = Ui.row(act);
        sec.setPadding(Ui.dp(act, 8), 0, Ui.dp(act, 8), 0);

        FrameLayout modeSlot = createSlot();
        modeBtn = createIcon(R.drawable.ic_repeat, 22, c.textDim);
        modeSlot.addView(modeBtn);
        modeSlot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                player.cycleMode();
                act.toast(modeLabel(player.mode()));
            }
        });
        Ui.tappable(modeSlot, act, c.textDim);
        sec.addView(modeSlot);

        FrameLayout starSlot = createSlot();
        starBtn = createIcon(R.drawable.ic_heart, 22, c.textDim);
        starSlot.addView(starBtn);
        starSlot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleStar(player.current());
            }
        });
        Ui.tappable(starSlot, act, c.danger);
        sec.addView(starSlot);

        FrameLayout volSlot = createSlot();
        volSlot.addView(createIcon(R.drawable.ic_volume, 22, c.textDim));
        volSlot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showVolumeDialog();
            }
        });
        Ui.tappable(volSlot, act, c.textDim);
        sec.addView(volSlot);
        box.addView(sec, Ui.lpMatchWrap());
        return box;
    }

    // ---------------- Tab 与下半区 ----------------

    /**
     * 下半区：只有歌词。
     *
     * 队列已经独立成页（顶部工具栏的队列入口），所以这里不再有「歌词 / 队列」标签，
     * 省下来的高度全部给歌词（原来两个面板挤在一起，队列只能显示两三行）。
     */
    private View buildLyricsArea(Theme.Colors c) {
        FrameLayout area = new FrameLayout(act);

        lyricsScroll = new ScrollView(act);
        lyricsScroll.setVerticalScrollBarEnabled(false);
        lyricsBox = Ui.column(act);
        lyricsScroll.addView(lyricsBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        lyricsScroll.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                applyLyricsPadding();
            }
        });
        lyricsPane = lyricsScroll;
        area.addView(lyricsPane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        return area;
    }

    // ---------------- 歌词 ----------------

    /**
     * 取歌词：先清空显示「加载中」，后台线程取服务端歌词（OpenSubsonic → 旧接口），
     * 再交给 {@link LyricsProvider}（它自己会做 LRCLIB / 网易云兜底），结果在主线程渲染。
     */
    private void loadLyrics(final Item song) {
        if (song == null) {
            lyricsSongId = "";
            renderLyrics(null);
            return;
        }
        // 互联网电台是直播流，没有歌词也不打服务端歌词接口
        if (song.streamUrl != null && song.streamUrl.length() > 0) {
            lyricsSongId = "";
            lyricsToken++;
            lyricsProvider.cancelAll();
            showLyricsMessage("电台直播（无歌词）");
            return;
        }
        final String id = song.id == null ? "" : song.id;
        if (id.length() > 0 && id.equals(lyricsSongId)) return; // 已加载 / 加载中

        lyricsSongId = id;
        lyricsToken++;
        final int token = lyricsToken;
        lyricsProvider.cancelAll(); // 取消上一首的兜底请求
        showLyricsMessage("歌词加载中…");

        final String artist = song.artist == null ? "" : song.artist;
        final String title = song.title == null ? "" : song.title;
        final int durationSec = song.durationSec;

        lib.run(new Library.Work<Lyrics>() {
            @Override
            public Lyrics run() {
                Lyrics server = null;
                // 1) OpenSubsonic 结构化歌词（阻塞方法，必须后台线程）
                try {
                    if (lib.client() != null && id.length() > 0) {
                        server = lib.client().getLyricsBySongId(id);
                    }
                } catch (Throwable ignored) {
                    server = null;
                }
                // 2) 旧接口兜底
                if (server == null || server.isEmpty()) {
                    try {
                        if (lib.client() != null) {
                            Lyrics alt = lib.client().getLyrics(artist, title);
                            if (alt != null && !alt.isEmpty()) server = alt;
                        }
                    } catch (Throwable ignored) {
                        // 保持 server 原值
                    }
                }
                return server;
            }
        }, new Library.Done<Lyrics>() {
            @Override
            public void ok(Lyrics value) {
                if (token != lyricsToken) return; // 已切歌，丢弃
                lyricsProvider.load(value, artist, title, durationSec, new LyricsProvider.Callback() {
                    @Override
                    public void onLyrics(Lyrics result) {
                        if (token != lyricsToken) return;
                        renderLyrics(result);
                    }
                });
            }

            @Override
            public void fail(String message) {
                if (token != lyricsToken) return;
                lyricsProvider.load(null, artist, title, durationSec, new LyricsProvider.Callback() {
                    @Override
                    public void onLyrics(Lyrics result) {
                        if (token != lyricsToken) return;
                        renderLyrics(result);
                    }
                });
            }
        });
    }

    /** 渲染歌词：同步歌词建行视图并立即定位；纯文本按行展示；无内容显示占位。 */
    private void renderLyrics(Lyrics result) {
        lyrics = result;
        currentLine = -1;
        lyricsBox.removeAllViews();
        lineViews.clear();

        if (result == null || result.isEmpty()) {
            showLyricsMessage("暂无歌词");
            return;
        }

        Theme.Colors c = Ui.colors(act);
        if (result.isSynced()) {
            for (int i = 0; i < result.lines.size(); i++) {
                Lyrics.Line line = result.lines.get(i);
                String text = line == null ? "" : line.text;
                if (text == null || text.trim().length() == 0) text = "♪";
                TextView tv = Ui.text(act, text, LYRIC_SIZE_NORMAL, c.textFaint);
                tv.setGravity(Gravity.CENTER);
                tv.setPadding(Ui.dp(act, 18), Ui.dp(act, 7), Ui.dp(act, 18), Ui.dp(act, 7));
                lyricsBox.addView(tv, Ui.lpMatchWrap());
                lineViews.add(tv);
            }
            lyricsScroll.scrollTo(0, 0);
            applyLyricsPadding();
            updateLyricHighlight(player.positionMs());
            return;
        }

        // 无时间轴：按行拆分展示，不高亮
        List<String> rows = splitLines(result.plainText);
        if (rows.isEmpty()) {
            showLyricsMessage("暂无歌词");
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            TextView tv = Ui.text(act, rows.get(i), 15, c.textDim);
            tv.setGravity(Gravity.CENTER);
            tv.setLineSpacing(Ui.dp(act, 4), 1f);
            tv.setPadding(Ui.dp(act, 18), Ui.dp(act, 4), Ui.dp(act, 18), Ui.dp(act, 4));
            lyricsBox.addView(tv, Ui.lpMatchWrap());
        }
        lyricsScroll.scrollTo(0, 0);
        applyLyricsPadding();
    }

    private void showLyricsMessage(String message) {
        if (lyricsBox == null) return;
        lyrics = null;
        currentLine = -1;
        lineViews.clear();
        lyricsBox.removeAllViews();
        Theme.Colors c = Ui.colors(act);
        TextView tv = Ui.text(act, message, 14, c.textFaint);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(Ui.dp(act, 24), Ui.dp(act, 40), Ui.dp(act, 24), Ui.dp(act, 40));
        lyricsBox.addView(tv, Ui.lpMatchWrap());
        applyLyricsPadding();
    }

    /** 同步歌词时给上下留出半个可视高度，才能把首/末行滚到中间 */
    private void applyLyricsPadding() {
        if (lyricsScroll == null || lyricsBox == null) return;
        int h = lyricsScroll.getHeight();
        if (h <= 0) return;
        boolean synced = lyrics != null && lyrics.isSynced() && !lineViews.isEmpty();
        int top = synced ? Math.max(0, h / 2 - Ui.dp(act, 18)) : Ui.dp(act, 16);
        int bottom = synced ? Math.max(Ui.dp(act, 24), h / 2) : Ui.dp(act, 40);
        if (lyricsBox.getPaddingTop() == top && lyricsBox.getPaddingBottom() == bottom) return;
        lyricsBox.setPadding(0, top, 0, bottom);
    }

    /** 按播放位置高亮当前行，并在行变化时把该行滚到中间。 */
    private void updateLyricHighlight(int positionMs) {
        if (lyrics == null || !lyrics.isSynced() || lineViews.isEmpty()) return;
        int index = lyrics.indexAt(positionMs / 1000.0);
        if (index == currentLine) return;
        currentLine = index;
        styleLyricLines();
        scrollLyricToCenter(index);
    }

    /** 只改已有 TextView 的属性：当前行高亮放大，前后行按距离渐隐。 */
    private void styleLyricLines() {
        Theme.Colors c = Ui.colors(act);
        for (int i = 0; i < lineViews.size(); i++) {
            TextView tv = lineViews.get(i);
            if (i == currentLine) {
                tv.setTextColor(c.accent);
                tv.setTextSize(LYRIC_SIZE_ACTIVE);
                tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                continue;
            }
            int distance = currentLine < 0 ? 99 : Math.abs(i - currentLine);
            int color;
            if (distance == 1) color = c.textDim;
            else if (distance == 2) color = Ui.alpha(c.textDim, 0.7f);
            else if (distance == 3) color = c.textFaint;
            else color = Ui.alpha(c.textFaint, 0.66f);
            tv.setTextColor(color);
            tv.setTextSize(LYRIC_SIZE_NORMAL);
            tv.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
        }
    }

    private void scrollLyricToCenter(final int index) {
        if (index < 0 || index >= lineViews.size()) return;
        final View line = lineViews.get(index);
        final ScrollView sv = lyricsScroll;
        // post 一下：字号刚变过，等这次 layout 完成再取 getTop/getHeight
        sv.post(new Runnable() {
            @Override
            public void run() {
                int target = line.getTop() - sv.getHeight() / 2 + line.getHeight() / 2;
                sv.smoothScrollTo(0, Math.max(0, target));
            }
        });
    }

    private static List<String> splitLines(String text) {
        List<String> out = new ArrayList<String>();
        if (text == null) return out;
        String[] raw = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (int i = 0; i < raw.length; i++) out.add(raw[i]);
        while (!out.isEmpty() && out.get(0).trim().length() == 0) out.remove(0);
        while (!out.isEmpty() && out.get(out.size() - 1).trim().length() == 0) out.remove(out.size() - 1);
        return out;
    }

    // ---------------- 状态同步 ----------------

    /** 换歌后刷新封面 / 文本 / 进度 / 收藏态 / 模式 / 队列高亮 / 歌词 */
    private void syncTrack() {
        if (cover == null) return;
        final Theme.Colors c = Ui.colors(act);
        final Item cur = player.current();

        if (cur == null) {
            titleView.setText("暂无播放内容");
            artistView.setText("");
            artistView.setVisibility(View.GONE);
            albumView.setText("");
            albumView.setVisibility(View.GONE);
            if (localBadge != null) localBadge.setVisibility(View.GONE);
            cover.setImageDrawable(null);
            cover.setBackground(Ui.rect(c.surfaceAlt, Ui.dp(act, 16)));
            posText.setText(SubsonicClient.fmtPos(0));
            durText.setText(SubsonicClient.fmtPos(0));
            seekBar.setMax(1);
            seekBar.setProgress(0);
            updateStar();
            lyricsSongId = "";
            lyricsToken++;
            lyricsProvider.cancelAll();
            renderLyrics(null);
            return;
        }

        titleView.setText(cur.title == null ? "" : cur.title);
        artistView.setText(cur.artist == null ? "" : cur.artist);
        artistView.setVisibility(artistView.getText().length() > 0 ? View.VISIBLE : View.GONE);
        albumView.setText(cur.album == null ? "" : cur.album);
        albumView.setVisibility(albumView.getText().length() > 0 ? View.VISIBLE : View.GONE);
        // 「本地」标志：整首已缓存在本机（换歌时要跟着更新）
        if (localBadge != null) {
            localBadge.setVisibility(player.isCachedLocally(cur) ? View.VISIBLE : View.GONE);
        }

        String url = "";
        if (cur.coverArt != null && cur.coverArt.length() > 0) url = lib.coverUrl(cur.coverArt, COVER_REQUEST_SIZE);
        else if (cur.coverUrl != null) url = cur.coverUrl;
        cover.setBackground(Ui.rect(c.surfaceAlt, Ui.dp(act, 16)));
        if (url != null && url.length() > 0) {
            CoverLoader.get(act).load(url, cover, 0);
        if (bgArt != null) {
            Item bgCur = player.current();
            if (bgCur != null && bgCur.coverArt != null && bgCur.coverArt.length() > 0) {
                CoverLoader.get(act).load(lib.coverUrl(bgCur.coverArt, 120), bgArt, 0);
            } else {
                bgArt.setImageDrawable(null);
            }
        }
        } else {
            cover.setImageDrawable(null);
        }

        updateStar();
        updateModeIcon();
        loadLyrics(cur);
    }

    /** 只更新播放按钮图标，且资源没变就不动 */
    private void updatePlayIcon(boolean playing) {
        if (playBtn == null) return;
        int res = playing ? R.drawable.ic_pause : R.drawable.ic_play;
        if (res == playIconRes) return;
        playIconRes = res;
        playBtn.setImageResource(res);
    }

    /** 刷新进度条与时间文本（拖动中交给拖动逻辑，不跟随播放） */
    private void updateProgress(int positionMs, int durationMs) {
        if (seekBar == null) return;
        final Item cur = player.current();
        int fallback = cur == null ? 0 : cur.durationSec * 1000;
        int total = durationMs > 0 ? durationMs : fallback;
        int max = total > 0 ? total : 1;
        if (seekBar.getMax() != max) seekBar.setMax(max);

        if (!dragging) {
            int progress = Math.max(0, Math.min(positionMs, max));
            seekBar.setProgress(progress);
            posText.setText(SubsonicClient.fmtPos(progress / 1000));
        }
        durText.setText(SubsonicClient.fmtPos(total / 1000));
    }

    private void updateModeIcon() {
        if (modeBtn == null) return;
        Theme.Colors c = Ui.colors(act);
        int mode = player.mode();
        int res;
        int tint;
        if (mode == Player.MODE_SHUFFLE) {
            res = R.drawable.ic_shuffle;
            tint = c.accent;
        } else if (mode == Player.MODE_REPEAT_ONE) {
            res = R.drawable.ic_repeat_one;
            tint = c.accent;
        } else if (mode == Player.MODE_REPEAT_ALL) {
            res = R.drawable.ic_repeat;
            tint = c.accent;
        } else {
            res = R.drawable.ic_repeat;
            tint = c.textDim;
        }
        modeBtn.setImageResource(res);
        modeBtn.setColorFilter(tint);
    }

    private void updateStar() {
        if (starBtn == null) return;
        Theme.Colors c = Ui.colors(act);
        Item cur = player.current();
        boolean starred = cur != null && cur.starred;
        starBtn.setColorFilter(starred ? c.danger : c.textDim);
    }

    private void toggleStar(final Item item) {
        if (item == null || item.id == null || item.id.length() == 0) return;
        final boolean target = !item.starred;
        lib.setStar(item.id, target, new Library.Done<Boolean>() {
            @Override
            public void ok(Boolean value) {
                item.starred = target;
                updateStar();
                act.favoriteChanged();
                act.toast(target ? "已收藏" : "已取消收藏");
            }

            @Override
            public void fail(String message) {
                act.toast(message);
            }
        });
    }

    private static String modeLabel(int mode) {
        if (mode == Player.MODE_SHUFFLE) return "随机播放";
        if (mode == Player.MODE_REPEAT_ALL) return "列表循环";
        if (mode == Player.MODE_REPEAT_ONE) return "单曲循环";
        return "顺序播放";
    }

    // ---------------- 小工具 ----------------

    /** 方形图标按钮容器（固定边长，图标居中） */
    private FrameLayout createBox(float sizeDp) {
        FrameLayout fl = new FrameLayout(act);
        fl.setLayoutParams(Ui.lp(Ui.dp(act, sizeDp), Ui.dp(act, sizeDp)));
        return fl;
    }

    /** 次要控制行的等分槽位（宽 48dp 高，横向平分） */
    private FrameLayout createSlot() {
        FrameLayout fl = new FrameLayout(act);
        fl.setLayoutParams(new LinearLayout.LayoutParams(0, Ui.dp(act, 48), 1f));
        return fl;
    }

    /** 居中图标（LayoutParams 由 FrameLayout 接管，不能直接用 Ui.icon 的 LinearLayout 参数） */
    private ImageView createIcon(int res, float sizeDp, int tint) {
        ImageView iv = Ui.icon(act, res, sizeDp, tint);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Ui.dp(act, sizeDp), Ui.dp(act, sizeDp));
        lp.gravity = Gravity.CENTER;
        iv.setLayoutParams(lp);
        return iv;
    }

    private void showVolumeDialog() {
        Theme.Colors c = Ui.colors(act);
        final boolean cast = casting();
        LinearLayout wrap = Ui.column(act);
        wrap.setPadding(Ui.dp(act, 24), Ui.dp(act, 10), Ui.dp(act, 24), 0);
        final int start = cast ? 50 : player.volumePercent();
        final TextView label = Ui.text(act, cast ? "音箱音量（读取中…）" : ("音量 " + start + "%"), 13, c.textDim);
        final SeekBar bar = new SeekBar(act);
        bar.setMax(100);
        bar.setProgress(start);
        try {
            bar.setProgressTintList(ColorStateList.valueOf(c.accent));
            bar.setThumbTintList(ColorStateList.valueOf(c.accent));
        } catch (Throwable ignored) {
            // 忽略：不影响功能
        }
        // 推送中：音量归**音箱**管（RenderingControl）。读数要发 SOAP，所以丢后台线程读。
        if (cast) {
            final com.lixscn.subsonicplayer.core.dlna.DlnaController d = dlna();
            lib.run(new com.lixscn.subsonicplayer.core.Library.Work<Integer>() {
                @Override
                public Integer run() {
                    return Integer.valueOf(d.volume());
                }
            }, new com.lixscn.subsonicplayer.core.Library.Done<Integer>() {
                @Override
                public void ok(Integer v) {
                    if (v == null || v.intValue() < 0) {
                        label.setText("音箱音量（该设备不支持读数）");
                        return;
                    }
                    bar.setProgress(v.intValue());
                    label.setText("音箱音量 " + v + "%");
                }

                @Override
                public void fail(String message) {
                    label.setText("音箱音量（读取失败）");
                }
            });
        }
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) return;
                if (cast) {
                    // 拖动过程只更新文字；真正发 SOAP 放到松手时（否则一次拖动会打出几十个请求）
                    label.setText("音箱音量 " + progress + "%");
                } else {
                    player.setVolumePercent(progress);
                    label.setText("音量 " + progress + "%");
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                if (cast) {
                    com.lixscn.subsonicplayer.core.dlna.DlnaController d = dlna();
                    if (d != null) d.setVolume(sb.getProgress());
                }
            }
        });
        wrap.addView(label, Ui.lpMatchWrap());
        wrap.addView(bar, Ui.lpMatchWrap());
        Ui.dialog(act).setTitle(cast ? "音箱音量" : "音量").setView(wrap).setPositiveButton("完成", null).show();
    }
}
