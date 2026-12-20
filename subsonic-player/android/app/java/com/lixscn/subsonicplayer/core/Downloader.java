package com.lixscn.subsonicplayer.core;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 「下载原文件」：把服务端 {@code download?id=} 返回的原始文件落到设备。
 *
 * <p>落盘策略：
 * <ul>
 *   <li>Android 10+（API 29+）优先插入 {@link MediaStore.Downloads}，文件出现在系统「下载」目录，
 *       其它 App/文件管理器可见；插入时用 {@code IS_PENDING} 标记，写完再清除，
 *       下载中途被杀不会留下半截文件被当成完整文件。</li>
 *   <li>MediaStore 不可用（个别定制 ROM）时退回到 App 专属外部目录
 *       （{@code Android/data/<pkg>/files/Music}），不需要任何存储权限。</li>
 * </ul>
 *
 * <p>服务端凭据都在 URL 里由 {@link SubsonicClient#downloadUrl} 构造，本类不碰密码、不打印 URL。
 * 所有回调都在主线程；进度按整数百分比回调（内容长度未知时不回调进度）。
 */
public final class Downloader {

    /** 主线程回调：进度（0-100）与最终结果 */
    public interface Callback {
        void onProgress(int percent);

        /** @param ok 是否成功；失败时 message 是原因，成功时是落盘位置说明 */
        void onDone(boolean ok, String message);
    }

    private Downloader() {
    }

    public static void download(Context ctx, final SubsonicClient client, final Item song,
                                final Callback cb) {
        final Context appCtx = ctx.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        if (client == null || song == null || song.id == null || song.id.length() == 0) {
            postDone(main, cb, false, "无法下载：曲目信息不完整");
            return;
        }
        final String url = client.downloadUrl(song.id);
        if (url == null || url.length() == 0) {
            postDone(main, cb, false, "无法下载：拿不到下载地址");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String message;
                try {
                    message = doDownload(appCtx, url, song, cb, main);
                    ok = true;
                } catch (Throwable t) {
                    String m = t.getMessage();
                    message = "下载失败：" + (m == null || m.length() == 0 ? t.getClass().getSimpleName() : m);
                }
                postDone(main, cb, ok, message);
            }
        }, "sp-download").start();
    }

    /** 阻塞下载，返回落盘位置说明；失败抛异常。可在任意线程调用。 */
    private static String doDownload(Context appCtx, String url, Item song,
                                     Callback cb, Handler main) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new IOException("服务端返回 HTTP " + code);
        }
        int total = conn.getContentLength();
        InputStream in = conn.getInputStream();

        String name = safeFileName(song);
        ContentResolver resolver = appCtx.getContentResolver();
        Uri uri = null;
        OutputStream out = null;
        String where;

        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, mimeOf(song));
                cv.put(MediaStore.Downloads.IS_PENDING, 1);
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) out = resolver.openOutputStream(uri);
            } catch (Throwable t) {
                uri = null;
                out = null;
            }
            where = "系统「下载」文件夹";
        } else {
            where = "";
        }

        if (out == null) {
            if (uri != null) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignored) {
                }
                uri = null;
            }
            File dir = appCtx.getExternalFilesDir(Environment.DIRECTORY_MUSIC);
            if (dir == null) dir = appCtx.getFilesDir();
            if (dir != null && !dir.exists()) dir.mkdirs();
            File f = new File(dir, name);
            out = new FileOutputStream(f);
            where = "应用目录 " + f.getAbsolutePath();
            uri = null;
        }

        long written = 0;
        int lastPct = -1;
        boolean ok = false;
        try {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                written += n;
                if (total > 0) {
                    int pct = (int) (written * 100L / total);
                    if (pct != lastPct) {
                        lastPct = pct;
                        postProgress(main, cb, Math.max(0, Math.min(100, pct)));
                    }
                }
            }
            out.flush();
            ok = true;
        } finally {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
            Http.closeQuietly(in);
        }

        if (!ok || written < 20000) {
            if (uri != null) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignored) {
                }
            }
            throw new IOException("下载不完整（只有 " + written + " 字节）");
        }
        if (uri != null) {
            try {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                resolver.update(uri, done, null, null);
            } catch (Throwable ignored) {
            }
        }
        return "已下载：" + name + "（" + where + "，" + (written / 1024) + " KB）";
    }

    private static void postProgress(Handler main, final Callback cb, final int pct) {
        if (cb == null) return;
        main.post(new Runnable() {
            @Override
            public void run() {
                cb.onProgress(pct);
            }
        });
    }

    private static void postDone(Handler main, final Callback cb, final boolean ok, final String message) {
        if (cb == null) return;
        main.post(new Runnable() {
            @Override
            public void run() {
                cb.onDone(ok, message);
            }
        });
    }

    /** 文件名：标题 + 后缀，过滤掉文件系统不允许的字符 */
    private static String safeFileName(Item song) {
        String base = song.title == null ? "" : song.title.trim();
        if (base.length() == 0) base = song.id;
        StringBuilder sb = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char ch = base.charAt(i);
            if ("/\\:*?\"<>|\n\r\t".indexOf(ch) >= 0) sb.append('_');
            else sb.append(ch);
        }
        String clean = sb.toString().trim();
        if (clean.length() == 0) clean = "song-" + song.id;
        if (clean.length() > 80) clean = clean.substring(0, 80);
        String ext = suffixOf(song);
        return ext.length() == 0 ? clean : clean + "." + ext;
    }

    private static String suffixOf(Item song) {
        String s = song.suffix == null ? "" : song.suffix.trim().toLowerCase();
        if (s.length() == 0) s = song.contentType == null ? "" : song.contentType.trim().toLowerCase();
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        int semi = s.indexOf(';');
        if (semi >= 0) s = s.substring(0, semi).trim();
        if ("mpeg".equals(s) || "mp3".equals(s)) return "mp3";
        if ("mp4".equals(s) || "m4a".equals(s) || "x-m4a".equals(s)) return "m4a";
        if ("flac".equals(s) || "x-flac".equals(s)) return "flac";
        if ("wav".equals(s) || "x-wav".equals(s) || "wave".equals(s)) return "wav";
        if ("ogg".equals(s) || "opus".equals(s)) return s;
        if ("ape".equals(s) || "x-ape".equals(s)) return "ape";
        if ("wavpack".equals(s) || "x-wv".equals(s) || "x-wavpack".equals(s)) return "wv";
        if ("dsf".equals(s) || "dff".equals(s)) return s;
        return s;
    }

    private static String mimeOf(Item song) {
        if (song.contentType != null && song.contentType.startsWith("audio/")) return song.contentType;
        String ext = suffixOf(song);
        if ("mp3".equals(ext)) return "audio/mpeg";
        if ("m4a".equals(ext)) return "audio/mp4";
        if ("flac".equals(ext)) return "audio/flac";
        if ("wav".equals(ext)) return "audio/wav";
        if ("ogg".equals(ext)) return "audio/ogg";
        if ("opus".equals(ext)) return "audio/opus";
        if ("ape".equals(ext)) return "audio/ape";
        if ("dsf".equals(ext) || "dff".equals(ext)) return "audio/dsf";
        return "audio/*";
    }
}
