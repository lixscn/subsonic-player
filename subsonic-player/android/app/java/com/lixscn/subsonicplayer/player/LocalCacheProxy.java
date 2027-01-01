package com.lixscn.subsonicplayer.player;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地回环缓存代理：BASS 边下边播时从 127.0.0.1 读取，上游只下一次并写入磁盘。
 *
 * <p>下载完成、播放器切到本地文件流后，原 BASS URL 流即可释放；磁盘文件继续留在播放缓存里。
 * 代理只监听本机回环，路径使用随机 token，不接受外部连接。
 */
public final class LocalCacheProxy {

    /** 由 Player 的下载线程更新，代理据此知道响应总长度与下载是否结束。 */
    public static final class DownloadState {
        private volatile long total = -1;
        private volatile boolean done;
        private volatile boolean failed;
        private volatile boolean cancelled;

        public void setTotal(long bytes) {
            if (bytes > 0) total = bytes;
        }

        public void finish(boolean ok) {
            done = true;
            failed = !ok;
        }

        /** 切歌 / 切网重新起播：让旧下载线程尽快退出（保留 .part，新任务可断点续传）。 */
        public void cancel() {
            cancelled = true;
        }

        long total() {
            return total;
        }

        boolean isDone() {
            return done;
        }

        boolean isFailed() {
            return failed;
        }

        public boolean isCancelled() {
            return cancelled;
        }
    }

    private static final class Task {
        final String suffix;
        final String mime;
        final File part;
        final File out;
        final DownloadState state;
        final long byteRateLimit;
        final long initialBurst;
        volatile boolean cancelled;

        Task(String suffix, File part, File out, DownloadState state,
             long byteRateLimit, long initialBurst) {
            this.suffix = suffix;
            this.mime = mimeFor(suffix);
            this.part = part;
            this.out = out;
            this.state = state;
            this.byteRateLimit = Math.max(0L, byteRateLimit);
            this.initialBurst = Math.max(0L, initialBurst);
        }
    }

    private static final Map<String, Task> TASKS = new ConcurrentHashMap<String, Task>();
    private static ServerSocket server;
    private static int port = -1;

    private LocalCacheProxy() {
    }

    /**
     * 注册一个正在由 Player 下载的文件，返回给 BASS 使用的本机 URL。
     *
     * @param part  下载中的 .part 文件
     * @param out   下载完成后的正式缓存文件
     * @param suffix 原始文件后缀（用于 MIME/URL 识别）
     */
    public static synchronized String register(File part, File out, String suffix,
                                               DownloadState state) throws IOException {
        return register(part, out, suffix, state, 0L, 0L);
    }

    /**
     * @param byteRateLimit 给 BASS 的持续供给上限（字节/秒），0=不限速
     * @param initialBurst  首个响应的初始预读字节数，之后按 byteRateLimit 放行
     */
    public static synchronized String register(File part, File out, String suffix,
                                               DownloadState state,
                                               long byteRateLimit, long initialBurst) throws IOException {
        ensureServer();
        String clean = suffix == null ? "" : suffix.toLowerCase(Locale.ROOT);
        if (!clean.matches("[a-z0-9]{1,6}")) clean = "bin";
        String token = UUID.randomUUID().toString().replace("-", "");
        TASKS.put(token, new Task(clean, part, out, state, byteRateLimit, initialBurst));
        return "http://127.0.0.1:" + port + "/" + token + "." + clean;
    }

    /** 释放 token；已建立的连接会在 BASS 关闭连接或下一次循环检查时退出。 */
    public static void unregisterUrl(String proxyUrl) {
        if (proxyUrl == null) return;
        try {
            int slash = proxyUrl.lastIndexOf('/');
            if (slash < 0 || slash + 1 >= proxyUrl.length()) return;
            String name = proxyUrl.substring(slash + 1);
            int dot = name.indexOf('.');
            String token = dot >= 0 ? name.substring(0, dot) : name;
            Task t = TASKS.remove(token);
            if (t != null) t.cancelled = true;
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void ensureServer() throws IOException {
        if (server != null && !server.isClosed()) return;
        server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (server != null && !server.isClosed()) {
                    try {
                        final Socket socket = server.accept();
                        Thread c = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handle(socket);
                            }
                        }, "LocalCacheProxy-conn");
                        c.setDaemon(true);
                        c.start();
                    } catch (Throwable e) {
                        if (server == null || server.isClosed()) break;
                        try {
                            Thread.sleep(30);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
        }, "LocalCacheProxy-accept");
        t.setDaemon(true);
        t.start();
    }

    private static void handle(Socket socket) {
        try (Socket s = socket) {
            s.setTcpNoDelay(true);
            InputStream input = new BufferedInputStream(s.getInputStream());
            OutputStream output = new BufferedOutputStream(s.getOutputStream(), 32768);
            String request = readLine(input);
            if (request == null || request.length() == 0) return;
            String[] first = request.split(" ");
            if (first.length < 2) return;
            String method = first[0];
            String path = first[1];
            String rangeHeader = null;
            String line;
            while ((line = readLine(input)) != null && line.length() > 0) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Range")) {
                    rangeHeader = line.substring(colon + 1).trim();
                }
            }
            while (path.startsWith("/")) path = path.substring(1);
            int dot = path.indexOf('.');
            String token = dot >= 0 ? path.substring(0, dot) : path;
            Task task = TASKS.get(token);
            if (task == null) {
                writeError(output, "404 Not Found");
                return;
            }
            long total = waitForTotal(task);
            if (task.cancelled) return;
            long start = 0;
            long end = -1;
            boolean hasRange = false;
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                String spec = rangeHeader.substring(6).trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    hasRange = true;
                    try {
                        String a = spec.substring(0, dash).trim();
                        String b = spec.substring(dash + 1).trim();
                        start = a.length() == 0 ? 0 : Long.parseLong(a);
                        end = b.length() == 0 ? -1 : Long.parseLong(b);
                    } catch (Exception ignored) {
                        hasRange = false;
                    }
                }
            }
            if (total > 0) {
                if (start < 0) start = 0;
                if (end < 0 || end >= total) end = total - 1;
                if (start > end) {
                    writeError(output, "416 Range Not Satisfiable");
                    return;
                }
            } else {
                if (start < 0) start = 0;
                if (end != -1 && end < start) end = -1;
            }
            long contentLength = (total > 0 && end >= 0) ? (end - start + 1) : -1;
            StringBuilder h = new StringBuilder();
            h.append(hasRange ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            h.append("Content-Type: ").append(task.mime).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            if (contentLength >= 0) {
                h.append("Content-Length: ").append(contentLength).append("\r\n");
            }
            if (hasRange && total > 0) {
                h.append("Content-Range: bytes ").append(start).append("-").append(end)
                        .append("/").append(total).append("\r\n");
            }
            h.append("Connection: close\r\n\r\n");
            output.write(h.toString().getBytes("US-ASCII"));
            output.flush();
            if ("HEAD".equalsIgnoreCase(method)) return;
            serve(task, output, start, end);
        } catch (Throwable ignored) {
        }
    }

    private static long waitForTotal(Task task) {
        long deadline = System.currentTimeMillis() + 30000L;
        while (!task.cancelled) {
            long t = task.state.total();
            if (t > 0) return t;
            if (task.state.isFailed()) return -1;
            if (task.state.isDone()) {
                File f = task.out.exists() ? task.out : task.part;
                if (f.exists() && f.length() > 0) return f.length();
                return -1;
            }
            if (System.currentTimeMillis() >= deadline) return -1;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
        }
        return -1;
    }

    private static void serve(Task task, OutputStream output, long start, long end) throws IOException {
        RandomAccessFile raf = null;
        byte[] buf = new byte[32768];
        long pos = start;
        long sent = 0;
        long startedNs = System.nanoTime();
        try {
            while (!task.cancelled) {
                // 限速只针对喂给 BASS 的节奏；上游写盘可以更快，这样磁盘先攒好、BASS Native 只保留有限预读。
                if (task.byteRateLimit > 0) {
                    long elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L;
                    long allowed = task.initialBurst + elapsedMs * task.byteRateLimit / 1000L;
                    if (sent >= allowed) {
                        long waitMs = (sent - allowed + 1) * 1000L / task.byteRateLimit;
                        try {
                            Thread.sleep(Math.max(5L, Math.min(200L, waitMs)));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        continue;
                    }
                }
                File f = task.part.exists() ? task.part
                        : (task.out.exists() ? task.out : null);
                if (raf == null && f != null) {
                    raf = new RandomAccessFile(f, "r");
                }
                if (raf != null) {
                    long len = raf.length();
                    if (pos < len) {
                        long want = Math.min(buf.length, len - pos);
                        if (end >= 0) want = Math.min(want, end - pos + 1);
                        if (want <= 0) break;
                        raf.seek(pos);
                        int n = raf.read(buf, 0, (int) want);
                        if (n > 0) {
                            output.write(buf, 0, n);
                            output.flush();
                            pos += n;
                            sent += n;
                            continue;
                        }
                    }
                }
                if (task.state.isDone()) {
                    if (raf == null) {
                        File f2 = task.out.exists() ? task.out : (task.part.exists() ? task.part : null);
                        if (f2 == null) break;
                        raf = new RandomAccessFile(f2, "r");
                        continue;
                    }
                    if (pos >= raf.length()) break;
                    continue;
                }
                if (task.state.isFailed()) {
                    if (raf == null || pos >= raf.length()) break;
                    continue;
                }
                try {
                    Thread.sleep(25);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = input.read()) != -1) {
            if (c == '\n') {
                byte[] a = b.toByteArray();
                int len = a.length;
                if (len > 0 && a[len - 1] == '\r') len--;
                return new String(a, 0, len, "ISO-8859-1");
            }
            if (b.size() < 8192) b.write(c);
        }
        if (b.size() == 0) return null;
        byte[] a = b.toByteArray();
        return new String(a, "ISO-8859-1");
    }

    private static void writeError(OutputStream output, String status) throws IOException {
        output.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes("US-ASCII"));
        output.flush();
    }

    private static String mimeFor(String suffix) {
        if ("flac".equals(suffix)) return "audio/flac";
        if ("wav".equals(suffix)) return "audio/wav";
        if ("mp3".equals(suffix)) return "audio/mpeg";
        if ("m4a".equals(suffix) || "mp4".equals(suffix) || "aac".equals(suffix)) return "audio/mp4";
        if ("ogg".equals(suffix)) return "audio/ogg";
        if ("opus".equals(suffix)) return "audio/opus";
        if ("ape".equals(suffix)) return "audio/x-ape";
        if ("wv".equals(suffix)) return "audio/x-wavpack";
        if ("dsf".equals(suffix) || "dff".equals(suffix)) return "audio/dsd";
        return "application/octet-stream";
    }
}
