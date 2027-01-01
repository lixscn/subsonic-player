/*
 * sp_bass.c —— BASS 的 JNI 包装层（Android）
 *
 * 为什么需要它：BASS 是 C 库（libbass.so），Android 端没有官方 Java 绑定，
 * 所以这里只暴露 App 真正需要的十来个函数，不做任何业务逻辑。
 *
 * 编译（等 NDK 就位后）：
 *   tools\build-native.ps1
 *
 * 设计要点：
 *  1) DSD 走 BASS_DSD_StreamCreateURL 直接流播（bassdsd 新版提供 URL 接口），
 *     失败时可退回「下载到本地再播」（BASS_DSD_StreamCreateFile）。
 *  2) 统一用「秒」为单位跨 JNI 传参，避免 Java 侧再关心 BASS_POS_BYTE 换算。
 *  3) 所有函数都返回状态码/0，不抛异常；错误码通过 sp_bass_error() 取。
 */
#include <jni.h>
#include <string.h>
#include <android/log.h>
#include "bass.h"

/* 加了这些 add-on 才有对应格式（缺失时对应函数指针为 0，运行时降级） */
#ifdef SP_HAVE_DSD
#include "bassdsd.h"
#endif
#ifdef SP_HAVE_FLAC
#include "bassflac.h"
#endif
#ifdef SP_HAVE_APE
#include "bassape.h"
#endif
#ifdef SP_HAVE_WV
#include "basswv.h"
#endif
#ifdef SP_HAVE_OPUS
#include "bassopus.h"
#endif

#define JNI_FN(name) Java_com_lixscn_subsonicplayer_player_bass_BassNative_##name

/* 流标志：STATUS 才会回调进度；FLOAT 提高精度。
 *
 * ⚠️ 这里**不能**加 BASS_STREAM_BLOCK（2026-09-17 移除）：BLOCK 是"分块下载、不可定位"，
 * 加上它之后 BASS_ChannelSetPosition 对网络流**永远返回 false**，后果是：
 *   1) 切网/断流后的"断点续播"实际从 0 重新开始（真机日志：续播定位 ok=false，pos 一直往前跑）；
 *   2) 播放页进度条拖动对**所有流式曲目**都无效（只是没人注意到）。
 * 桌面端（同一台服务器、同一套 BASS）一直是不带 BLOCK 的 BASS_StreamCreateURL，
 * 拖动/定位都正常 —— 两端行为对齐。
 * 起播速度不靠 BLOCK：见 nativeInit 里的 NET_PREBUF=10% + PREBUF_WAIT=0。 */
#define SP_STREAM_FLAGS (BASS_STREAM_STATUS | BASS_SAMPLE_FLOAT)

/* BASS 自带网络模块**不含 HTTPS**（未加载 SSL 插件时建 https 流会返回 BASS_ERROR_SSL=10）。
   bass_ssl 是纯插件：加载即生效，不需要调用任何函数，所以这里用 BASS_PluginLoad 挂上。 */
static HPLUGIN sp_ssl_plugin = 0;

static void sp_load_ssl(void) {
    if (sp_ssl_plugin) return;
    /* Android 的 dlopen 会在应用 nativeLibraryDir 里找带 soname 的库 */
    sp_ssl_plugin = BASS_PluginLoad("libbass_ssl.so", 0);
    if (!sp_ssl_plugin) sp_ssl_plugin = BASS_PluginLoad("bass_ssl", 0);
}

/* ★ 格式 add-on 必须**显式** BASS_PluginLoad 才生效 —— 只把 .so 链进来（DT_NEEDED）没用。
   真机教训（2026-09-17）：`.ape` 走 URL 建流回 BASS_ERROR_FILEFORM(41)，整首下到本地再建流**还是 41**，
   于是被上层当成「坏文件」跳过（还白下了 28MB）。原因是 bassape/basswv/bassdsd 从来没被 PluginLoad 过；
   而 mp3 / mp4(aac,alac) / flac / wav / ogg 是 BASS 核心自带的，所以那些格式一直正常，
   让人误以为「APE/WavPack/DSD 安卓端就是不支持」。
   加载失败不影响其它格式（返回 0 而已），所以这里不判错。 */
static void sp_load_plugins(void) {
    static int done = 0;
    if (done) return;
    done = 1;
#ifdef SP_HAVE_DSD
    BASS_PluginLoad("libbassdsd.so", 0);
#endif
#ifdef SP_HAVE_FLAC
    BASS_PluginLoad("libbassflac.so", 0);      /* 核心已带，多载无害 */
#endif
#ifdef SP_HAVE_APE
    BASS_PluginLoad("libbassape.so", 0);
#endif
#ifdef SP_HAVE_WV
    BASS_PluginLoad("libbasswv.so", 0);
#endif
#ifdef SP_HAVE_OPUS
    BASS_PluginLoad("libbassopus.so", 0);
#endif
    /* MP4/AAC 核心一般自带；老核心/老设备上它是个 add-on，顺带挂上 */
    BASS_PluginLoad("libbass_aac.so", 0);
}

JNIEXPORT jboolean JNICALL JNI_FN(nativeInit)(JNIEnv *env, jclass clazz, jint device, jint freq) {
    (void) env; (void) clazz;
    /* ★ 设备周期/缓冲必须放在 BASS_Init **之前**（文档：只影响之后再初始化的设备）。
       DEV_PERIOD 默认 10ms = 每秒唤醒 100 次；20ms 砍半到 50 次（音乐场景延迟 +10ms 无感）。
       DEV_BUFFER 必须 >= 2×period 且 <50ms —— 到 50ms 会关掉 AAudio fastpath，反而更费电。 */
    BASS_SetConfig(BASS_CONFIG_DEV_PERIOD, 20);
    BASS_SetConfig(BASS_CONFIG_DEV_BUFFER, 40);
    /* -1 = 默认设备；BASS_DEVICE_LATENCY 让 BASS 自己算缓冲，移动端更稳 */
    if (!BASS_Init(device, (DWORD) freq, BASS_DEVICE_LATENCY, NULL, NULL)) {
        DWORD err = BASS_ErrorGetCode();
        /* 已经初始化过（重复 init）不算失败 */
        if (err != BASS_ERROR_ALREADY) return JNI_FALSE;
    }
    sp_load_ssl();                                     /* HTTPS 支持（流地址是 https://） */
    sp_load_plugins();                                 /* FLAC/APE/WavPack/DSD/Opus/AAC add-on */
    BASS_SetConfig(BASS_CONFIG_NET_TIMEOUT, 15000);   /* 网络流超时 */
    /* 网络缓冲与预缓冲（单位要说清楚，别像我上次把百分比当毫秒）：
       BASS_CONFIG_NET_BUFFER    = 缓冲长度，单位**毫秒**（默认 5000）
       BASS_CONFIG_NET_PREBUF    = 开播前先填到缓冲的**百分比**（0-100）
       BASS_CONFIG_NET_READTIMEOUT = 多久收不到数据判定连接已断，单位**毫秒**（默认 5000）
       高码率 WAV 一首可达 120MB（约 530 KB/s），缓冲给足才不卡。 */
    /* 缓冲策略（高码率 WAV 一首可达 120MB / 约 530KB/s，公网回源抖动大）：
       - BUFFER 放到 60 秒：起播后 BASS 会持续保持这么长的"余量"，抗抖主要靠它
         （代价仅内存：最坏情况约 30MB，普通码率曲目可忽略）
       - PREBUF 保持小值 + PREBUF_WAIT=0：起播要快，不为了填满缓冲让人干等 */
    /* 缓冲策略（2026-09-17 调整：链路已直连变快，60 秒太费流量）：
       - BUFFER = 30 秒：BASS 会持续保持这么长的"余量"抗抖；**它同时也是流量浪费的上限** ——
         每次切歌/停止时，已经提前下好但没听过的那部分就白费了，60 秒在高码率下意味着
         每次切歌最多扔掉十几 MB。链路从 DERP 中继换成直连后（378KB/s）30 秒足够。
       - PREBUF 保持小值 + PREBUF_WAIT=0：起播要快，不为了填满缓冲让人干等 */
    /* ★ 官方语义修正（2026-09-20 专家核对）：没开 BASS_STREAM_BLOCK 时，NET_BUFFER **不是**
       「滚动余量」——它只是 PREBUF 的基数与恢复水位；没开 BLOCK 时 BASS 会把整首文件下完并保留
       （所以内存会随文件线性增长，120MB WAV 全在 native 堆里）。
       因此 15s×20% = 3s 起播余量，与旧配置 30s×10% 完全等效，但起播恢复门槛更清楚。 */
    BASS_SetConfig(BASS_CONFIG_NET_BUFFER, 15000);
    BASS_SetConfig(BASS_CONFIG_NET_PREBUF, 20);           /* 起播/恢复目标 20% */
    BASS_SetConfig(BASS_CONFIG_NET_PREBUF_WAIT, 0);       /* 不阻塞 BASS_ChannelPlay（否则主线程 ANR） */
    BASS_SetConfig(BASS_CONFIG_NET_READTIMEOUT, 30000);   /* 30 秒收不到数据才判死（不要调小：慢链路会被误杀） */
    /* 显式声明：updateperiod 默认就是 100ms（省电端，别再降）；通道缓冲 1s 抗调度抖动，音乐无感 */
    BASS_SetConfig(BASS_CONFIG_UPDATEPERIOD, 100);
    BASS_SetConfig(BASS_CONFIG_BUFFER, 1000);
    {   /* 打印生效后的配置，真机日志里可核对 */
        BASS_INFO info; memset(&info, 0, sizeof(info));
        BASS_GetInfo(&info);
        __android_log_print(ANDROID_LOG_WARN, "spbass",
            "BASS 配置生效: dev_period=%d dev_buffer=%d updateperiod=%d buffer=%d net_buffer=%d prebuf=%d freq=%d minbuf=%d",
            (int) BASS_GetConfig(BASS_CONFIG_DEV_PERIOD),
            (int) BASS_GetConfig(BASS_CONFIG_DEV_BUFFER),
            (int) BASS_GetConfig(BASS_CONFIG_UPDATEPERIOD),
            (int) BASS_GetConfig(BASS_CONFIG_BUFFER),
            (int) BASS_GetConfig(BASS_CONFIG_NET_BUFFER),
            (int) BASS_GetConfig(BASS_CONFIG_NET_PREBUF),
            (int) info.freq, (int) info.minbuf);
    }
    return JNI_TRUE;
}

/* 从 URL 建流（http/https 均可，鉴权参数直接带在 query 里） */
/* 断流自动续传：网络抖动导致 BASS 内部断流时，让它自己重连并接着下，
   而不是等 Java 侧发现 STOPPED 再整条重建（那样起播/定位都会重来一遍）。 */
static void sp_enable_resume(HSTREAM h) {
    if (!h) return;
    /* ★ 不要设 BASS_ATTRIB_NET_RESUME=1（2026-09-20 专家指出）：
       它的含义是「下载缓冲填到 1% 就恢复播放」——30s 缓冲下只填 300ms 数据就恢复，
       一恢复立刻又 stall，来回抖；而且它会把 PREBUF 的恢复水位覆盖掉。
       留空即可：BASS 会用 PREBUF(20%) 作为恢复目标，并在支持 Range 的服务器上**自己重连**。 */
}

JNIEXPORT jlong JNICALL JNI_FN(nativeStreamCreateUrl)(JNIEnv *env, jclass clazz, jstring url) {
    (void) clazz;
    if (url == NULL) return 0;
    const char *u = (*env)->GetStringUTFChars(env, url, NULL);
    if (u == NULL) return 0;
    HSTREAM h = BASS_StreamCreateURL(u, 0, SP_STREAM_FLAGS, NULL, NULL);
    (*env)->ReleaseStringUTFChars(env, url, u);
    sp_enable_resume(h);
    return (jlong) h;
}

/* 本地回环代理专用的 URL 建流：带 BASS_STREAM_BLOCK。
 *
 * 为什么不带 BLOCK 的 URL 流不行（2027-01 真机复测）：
 *   BASS 对普通 URL 流会把整首文件下载并保留在 native 堆（见上方 nativeInit 注释）。
 *   真机 1.3.1 播放 57MB FLAC 时，边下边播期间 Native 仍涨到 142MB（切本地文件流后才降），
 *   MIUI 的 PowerKeeper 会在播放中把前台服务 AutoPowerKill 掉。
 *
 * 这里只对 Player 的本地代理 URL 使用 BLOCK：
 *   - 代理只交付已落盘的数据，按播放进度限速供给；
 *   - BLOCK 模式按块消费、不整首缓存，Native 只保留有限缓冲；
 *   - 代理阶段不可 seek，但下载完成（几百毫秒~一两分钟，取决于上游带宽）后玩家会切到
 *     完整本地文件流，恢复可 seek 与断点续播。普通直连 URL 流仍走上面的非 BLOCK 版本。 */
JNIEXPORT jlong JNICALL JNI_FN(nativeStreamCreateUrlBlocking)(JNIEnv *env, jclass clazz, jstring url) {
    (void) clazz;
    if (url == NULL) return 0;
    const char *u = (*env)->GetStringUTFChars(env, url, NULL);
    if (u == NULL) return 0;
    HSTREAM h = BASS_StreamCreateURL(u, 0, SP_STREAM_FLAGS | BASS_STREAM_BLOCK, NULL, NULL);
    (*env)->ReleaseStringUTFChars(env, url, u);
    return (jlong) h;
}

/* 从本地文件建流（含 WAV 24/32bit、FLAC、APE、WavPack、Opus 等） */
JNIEXPORT jlong JNICALL JNI_FN(nativeStreamCreateFile)(JNIEnv *env, jclass clazz, jstring path) {
    (void) clazz;
    if (path == NULL) return 0;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return 0;
    HSTREAM h = BASS_StreamCreateFile(FALSE, p, 0, 0, SP_STREAM_FLAGS);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return (jlong) h;
}

/* DSD（.dsf/.dff）只能从本地文件建流：bassdsd 没有 URL 版接口 */
JNIEXPORT jlong JNICALL JNI_FN(nativeDsdCreateFile)(JNIEnv *env, jclass clazz, jstring path) {
    (void) clazz;
#ifdef SP_HAVE_DSD
    if (path == NULL) return 0;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return 0;
    HSTREAM h = BASS_DSD_StreamCreateFile(FALSE, p, 0, 0, SP_STREAM_FLAGS, 0);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return (jlong) h;
#else
    (void) env; (void) path;
    return 0;   /* 编译时没带 bassdsd */
#endif
}

/* DSD 的 URL 版：bassdsd 确实提供 BASS_DSD_StreamCreateURL（旧版没有，新版有），
   所以 .dsf 也能边下边播，不需要先整文件下载。 */
JNIEXPORT jlong JNICALL JNI_FN(nativeDsdStreamCreateUrl)(JNIEnv *env, jclass clazz, jstring url) {
    (void) clazz;
#ifdef SP_HAVE_DSD
    if (url == NULL) return 0;
    const char *u = (*env)->GetStringUTFChars(env, url, NULL);
    if (u == NULL) return 0;
    HSTREAM h = BASS_DSD_StreamCreateURL(u, 0, SP_STREAM_FLAGS, NULL, NULL, 0);
    (*env)->ReleaseStringUTFChars(env, url, u);
    sp_enable_resume(h);
    return (jlong) h;
#else
    (void) env; (void) url;
    return 0;
#endif
}

/* DSD 代理流的 BLOCK 版本：理由同 nativeStreamCreateUrlBlocking（DSD 单曲动辄上百 MB）。 */
JNIEXPORT jlong JNICALL JNI_FN(nativeDsdStreamCreateUrlBlocking)(JNIEnv *env, jclass clazz, jstring url) {
    (void) clazz;
#ifdef SP_HAVE_DSD
    if (url == NULL) return 0;
    const char *u = (*env)->GetStringUTFChars(env, url, NULL);
    if (u == NULL) return 0;
    HSTREAM h = BASS_DSD_StreamCreateURL(u, 0, SP_STREAM_FLAGS | BASS_STREAM_BLOCK, NULL, NULL, 0);
    (*env)->ReleaseStringUTFChars(env, url, u);
    return (jlong) h;
#else
    (void) env; (void) url;
    return 0;
#endif
}

JNIEXPORT jboolean JNICALL JNI_FN(nativePlay)(JNIEnv *env, jclass clazz, jlong handle, jboolean restart) {
    (void) env; (void) clazz;
    if (handle == 0) return JNI_FALSE;
    return BASS_ChannelPlay((HCHANNEL) handle, restart ? TRUE : FALSE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL JNI_FN(nativePause)(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env; (void) clazz;
    if (handle) BASS_ChannelPause((HCHANNEL) handle);
}

JNIEXPORT void JNICALL JNI_FN(nativeStop)(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env; (void) clazz;
    if (handle) BASS_ChannelStop((HCHANNEL) handle);
}

JNIEXPORT void JNICALL JNI_FN(nativeFreeStream)(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env; (void) clazz;
    if (handle) BASS_StreamFree((HSTREAM) handle);
}

/* 0=已停止 1=播放中 2=暂停 3=缓冲中(网络流 stalled) */
JNIEXPORT jint JNICALL JNI_FN(nativeState)(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env; (void) clazz;
    if (handle == 0) return 0;
    return (jint) BASS_ChannelIsActive((HCHANNEL) handle);
}

JNIEXPORT jdouble JNICALL JNI_FN(nativePositionSec)(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env; (void) clazz;
    if (handle == 0) return 0;
    QWORD pos = BASS_ChannelGetPosition((HCHANNEL) handle, BASS_POS_BYTE);
    if (pos == (QWORD) -1) return 0;
    return BASS_ChannelBytes2Seconds((HCHANNEL) handle, pos);
}

JNIEXPORT jdouble JNICALL JNI_FN(nativeDurationSec)(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env; (void) clazz;
    if (handle == 0) return 0;
    QWORD len = BASS_ChannelGetLength((HCHANNEL) handle, BASS_POS_BYTE);
    if (len == (QWORD) -1) return 0;   /* 网络流未知长度 */
    return BASS_ChannelBytes2Seconds((HCHANNEL) handle, len);
}

JNIEXPORT jboolean JNICALL JNI_FN(nativeSeekSec)(JNIEnv *env, jclass clazz, jlong handle, jdouble sec) {
    (void) env; (void) clazz;
    if (handle == 0) return JNI_FALSE;
    QWORD pos = BASS_ChannelSeconds2Bytes((HCHANNEL) handle, sec);
    /* 某些网络流不支持任意定位，失败时如实返回 false，由 UI 提示 */
    return BASS_ChannelSetPosition((HCHANNEL) handle, pos, BASS_POS_BYTE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL JNI_FN(nativeSetVolume)(JNIEnv *env, jclass clazz, jlong handle, jfloat v) {
    (void) env; (void) clazz;
    if (handle == 0) return;
    if (v < 0) v = 0;
    if (v > 1) v = 1;
    BASS_ChannelSetAttribute((HCHANNEL) handle, BASS_ATTRIB_VOL, v);
}

/* BASS 错误码：Java 侧映射成可读文案（未知格式 / 网络失败 / 解码失败） */
JNIEXPORT jint JNICALL JNI_FN(nativeErrorCode)(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    return (jint) BASS_ErrorGetCode();
}

/* 当前是否整体可播（BASS_ACTIVE_STALLED 时说明网速跟不上） */
JNIEXPORT jboolean JNICALL JNI_FN(nativeIsStalled)(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env; (void) clazz;
    if (handle == 0) return JNI_FALSE;
    return BASS_ChannelIsActive((HCHANNEL) handle) == BASS_ACTIVE_STALLED ? JNI_TRUE : JNI_FALSE;
}
