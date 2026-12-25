package com.lixscn.subsonicplayer.core;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import com.lixscn.subsonicplayer.R;
import com.lixscn.subsonicplayer.MainActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Locale;

/**
 * 声屿客户端自更新（Android 4.4+ / Java 8）：
 * 从当前声屿服务下载 RSA 签名清单 → 校验 → 优先下载块级差分 → 旧 APK 本机回放 → 校验新 APK → 交系统安装器。
 * 不请求安装未知应用的静默权限，最终安装确认由 Android 用户完成。
 */
public final class UpdateManager {
    private static final String TAG = "SPUpdate";
    private static final String KEY_ID = "xingyu-release-2026-rsa3072";
    // 官方更新渠道与当前音乐服务完全无关：GitHub Releases 主源，失败回退自建官网镜像。
    private static final String[] SOURCES = {
        "https://github.com/lixscn/subsonic-player/releases/latest/download/",
        "https://www.lixs.fun/updates/"
    };
    private static final String MANIFEST = "xingyu-android-manifest.json";
    private static final String PUBLIC_KEY =
        "MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAqjutD5FGe2IVNRLFNPv5" +
        "E6NCRhSbTIouHo6MsOetHfLXnx7PGKKvfR3H7TDEhMHnMb+eqdfQURdHNPrXoPpM" +
        "4f4Zw2qCXQPa25fgF6ovNIT9Lez/Hyy45GNH/s39JmqWLtOCwuscgxZIjvLB2qNe" +
        "Tp5IA/xeKsaUR6DKnNjIMCLvmk1m6GOzjXwcZx9h9NWUh+B+gBulcBQHAb+j9lmZ" +
        "BmodQl18TUl1PbSojOWoASrPo1EydLjxTgcWysNJRnMWD1qlE91p3HHfi5c5nL+9" +
        "Oj3m9saHe0pnHS3Irg3TsuhW+zKdmoLL1jLzU3vTvz7pViQbHIx3UaEUQsw+u9Tf" +
        "zQTjyF3WLYkEHAIIXT6d3wtUgEx0xPBoU/BE27wsmRSuaeeYawPiPrrp9+ZieTkr" +
        "77qGsoAeT0LjQ2aBgCJmba4Cmykw9S8u41sos+tth1NkO9H2nBuC9RHzFOD1kFs6" +
        "xgVgtH7pRkvd8dhUhCtTFYDb9s6sKhmgvLGObub2GCahAgMBAAE=";
    private static volatile boolean checking;

    private UpdateManager() {}

    public static void autoCheck(final Activity act) { check(act, false); }

    public static void check(final Activity act, final boolean manual) {
        if (checking) return;
        checking = true;
        new Thread(new Runnable() { public void run() {
            try {
                final JSONObject meta = fetchUpdate(act);
                if (meta == null) {
                    if (manual) toast(act, "当前已是最新版本");
                    return;
                }
                final File apk = downloadVerified(act, meta);
                final String ver = meta.optString("versionName", "");
                final StringBuilder notes = new StringBuilder();
                JSONArray arr = meta.optJSONArray("notes");
                if (arr != null) for (int i = 0; i < arr.length(); i++) notes.append("· ").append(arr.optString(i)).append('\n');
                Log.i(TAG, "更新已校验 version=" + ver + " path=" + apk.getName());
                act.runOnUiThread(new Runnable() { public void run() {
                    new AlertDialog.Builder(act).setTitle("声屿音乐 " + ver + " 已就绪")
                        .setMessage(notes + "\n更新包已通过签名与完整性校验，点击安装后由系统确认。")
                        .setPositiveButton("立即安装", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { install(act, apk); } })
                        .setNegativeButton("稍后", null).show();
                }});
            } catch (Exception e) {
                Log.w(TAG, "检查更新失败: " + e.getClass().getSimpleName() + " " + e.getMessage());
                if (manual) toast(act, "检查更新失败，请稍后重试");
            } finally { checking = false; }
        }}, "sp-update").start();
    }

    private static JSONObject fetchUpdate(Activity act) throws Exception {
        Exception last = null;
        for (String base : SOURCES) {
            try {
                byte[] raw = readAll(new URL(base + MANIFEST).openStream(), 1024 * 1024);
                JSONObject env = new JSONObject(new String(raw, Charset.forName("UTF-8")));
                if (!KEY_ID.equals(env.optString("keyId"))) throw new SecurityException("未知发布密钥");
                byte[] payload = android.util.Base64.decode(env.getString("payload"), android.util.Base64.DEFAULT);
                byte[] sig = android.util.Base64.decode(env.getString("signature"), android.util.Base64.DEFAULT);
                PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(android.util.Base64.decode(PUBLIC_KEY, android.util.Base64.DEFAULT)));
                Signature v = Signature.getInstance("SHA256withRSA");
                v.initVerify(key); v.update(payload);
                if (!v.verify(sig)) throw new SecurityException("更新清单签名无效");
                JSONObject meta = new JSONObject(new String(payload, Charset.forName("UTF-8")));
                if (!"android".equals(meta.optString("platform"))) throw new SecurityException("平台不匹配");
                long current;
                if (Build.VERSION.SDK_INT >= 28) current = act.getPackageManager().getPackageInfo(act.getPackageName(), 0).getLongVersionCode();
                else current = act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionCode;
                meta.put("_sourceBase", base);
                if (meta.optLong("versionCode", 0) <= current) return null;
                return meta;
            } catch (Exception e) { last = e; }
        }
        throw last == null ? new java.io.IOException("无可用更新源") : last;
    }

    /** 清单可以来自 Releases 或官网镜像；资源名取路径末段，再拼到当前已验签清单的来源。 */
    private static String assetUrl(JSONObject meta, String url) throws Exception {
        String file = url.substring(url.lastIndexOf('/') + 1);
        return meta.getString("_sourceBase") + file;
    }

    private static File updateDir(Context ctx) {
        File d = new File(ctx.getExternalFilesDir(null), "updates");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File downloadVerified(Activity act, JSONObject meta) throws Exception {
        JSONObject art = meta.getJSONObject("artifact");
        JSONObject delta = meta.optJSONObject("delta");
        File target = new File(updateDir(act), "xingyu-update.apk");
        String installedName = act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName;
        if (delta != null && "xy-block-v1".equals(delta.optString("algorithm"))
                && installedName.equals(delta.optString("fromVersionName"))) {
            File part = new File(updateDir(act), "update.delta");
            download(assetUrl(meta, delta.getString("url")), part, (int) delta.optLong("size", -1));
            if (!sha256File(part).equals(delta.getString("sha256"))) throw new SecurityException("差分摘要不匹配");
            File oldApk = new File(act.getApplicationInfo().sourceDir);
            applyDelta(oldApk, part, target, art.getString("sha256"));
            part.delete();
            Log.i(TAG, "增量还原完成 from=" + installedName + " via=" + delta.getString("url"));
        } else {
            download(assetUrl(meta, art.getString("url")), target, art.optLong("size", -1));
        }
        long size = target.length();
        if (size <= 0 || size != art.optLong("size", size) || !sha256File(target).equals(art.getString("sha256")))
            throw new SecurityException("更新包摘要不匹配");
        return target;
    }

    private static void download(String address, File out, long expected) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(true);
        c.setRequestProperty("Accept-Encoding", "identity");
        try {
            if (c.getResponseCode() != 200) throw new java.io.IOException("更新下载 HTTP " + c.getResponseCode());
            long total = c.getContentLengthLong(); if (expected > 0 && total > 0 && total != expected) throw new java.io.IOException("长度不符");
            File tmp = new File(out.getParentFile(), out.getName() + ".part");
            InputStream in = new BufferedInputStream(c.getInputStream()); FileOutputStream os = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[65536]; long n = 0; int r;
                while ((r = in.read(buf)) != -1) { os.write(buf, 0, r); n += r; if (n > 512L * 1024 * 1024) throw new java.io.IOException("文件过大"); }
                os.getFD().sync();
                if (expected > 0 && n != expected) throw new java.io.IOException("下载不完整");
            } finally { try { os.close(); } finally { in.close(); } }
            if (out.exists()) out.delete();
            if (!tmp.renameTo(out)) throw new java.io.IOException("暂存文件替换失败");
        } finally { c.disconnect(); }
    }

    /** 二进制格式：魔数 XYD1 + 大端 4 字节计划长度 + UTF-8 JSON 计划 + 仅包含新内容的字节段。 */
    private static void applyDelta(File oldApk, File delta, File out, String expectedDigest) throws Exception {
        byte[] all = readAll(new FileInputStream(delta), 256 * 1024 * 1024);
        if (all.length < 8 || all[0] != 'X' || all[1] != 'Y' || all[2] != 'D' || all[3] != '1') throw new SecurityException("差分格式无效");
        int planLen = ((all[4] & 0xff) << 24) | ((all[5] & 0xff) << 16) | ((all[6] & 0xff) << 8) | (all[7] & 0xff);
        if (planLen <= 0 || planLen > all.length - 8) throw new SecurityException("差分计划无效");
        JSONObject plan = new JSONObject(new String(all, 8, planLen, Charset.forName("UTF-8")));
        if (!"xy-block-v1".equals(plan.getString("algorithm")) || !sha256File(oldApk).equals(plan.getString("sourceSha256"))) throw new SecurityException("差分不适用于当前版本");
        if (all.length - 8 - planLen > 256 * 1024 * 1024) throw new SecurityException("差分内容过大");
        JSONArray ops = plan.getJSONArray("ops"); int dataBase = 8 + planLen;
        File tmp = new File(out.getParentFile(), out.getName() + ".part");
        RandomAccessFile src = new RandomAccessFile(oldApk, "r"); FileOutputStream os = new FileOutputStream(tmp);
        MessageDigest md = MessageDigest.getInstance("SHA-256"); long written = 0;
        try {
            for (int i = 0; i < ops.length(); i++) {
                JSONArray op = ops.getJSONArray(i); String kind = op.getString(0); int off = op.getInt(1), len = op.getInt(2);
                if (len < 0 || len > 1024 * 1024 || written + len > 256L * 1024 * 1024) throw new SecurityException("差分操作越界");
                byte[] buf = new byte[len];
                if ("c".equals(kind)) { if ((long) off + len > src.length()) throw new SecurityException("旧包偏移越界"); src.seek(off); src.readFully(buf); }
                else if ("d".equals(kind)) { if (off < 0 || dataBase + (long) off + len > all.length) throw new SecurityException("差分数据越界"); System.arraycopy(all, dataBase + off, buf, 0, len); }
                else throw new SecurityException("未知差分操作");
                os.write(buf); md.update(buf); written += len;
            }
            os.getFD().sync();
        } finally { try { src.close(); } finally { os.close(); } }
        String got = hex(md.digest());
        if (written != plan.getLong("newSize") || !got.equals(plan.getString("newSha256")) || !got.equals(expectedDigest)) {
            tmp.delete(); throw new SecurityException("增量还原校验失败");
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) throw new java.io.IOException("新 APK 落盘失败");
    }

    private static void install(Activity act, File apk) {
        try {
            if (Build.VERSION.SDK_INT >= 26 && !act.getPackageManager().canRequestPackageInstalls()) {
                toast(act, "请允许声屿音乐安装应用，返回后再点一次检查更新");
                act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.getPackageName())));
                return;
            }
            Uri uri = Uri.parse("content://" + act.getPackageName() + ".updates/" + apk.getName());
            Intent it = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            act.startActivity(it);
        } catch (Exception e) { Log.w(TAG, "无法调起系统安装器: " + e.getMessage()); toast(act, "无法调起系统安装器"); }
    }

    private static void toast(final Activity act, final String msg) {
        act.runOnUiThread(new Runnable() { public void run() { android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_LONG).show(); } });
    }

    private static byte[] readAll(InputStream in, int limit) throws Exception {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] b = new byte[65536]; int r, n = 0;
            while ((r = in.read(b)) != -1) { n += r; if (n > limit) throw new java.io.IOException("超过大小限制"); bo.write(b, 0, r); }
            return bo.toByteArray();
        } finally { in.close(); }
    }

    private static String sha256File(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256"); FileInputStream in = new FileInputStream(f);
        try { byte[] b = new byte[65536]; int r; while ((r = in.read(b)) != -1) md.update(b, 0, r); } finally { in.close(); }
        return hex(md.digest());
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x & 0xff)); return s.toString();
    }
}
