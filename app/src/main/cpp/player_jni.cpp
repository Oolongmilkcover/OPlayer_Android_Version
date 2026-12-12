#include <jni.h>

#include <android/log.h>
#include <android/native_window_jni.h>
#include <pthread.h>

#include <atomic>
#include <mutex>
#include <string>

#include "audio_sink.h"
#include "op/op_player.h"
#include "video_renderer.h"

/* =============================================================================
 *  player_jni.cpp —— Kotlin 与 op-SDK 之间的唯一通道（JNI 桥）
 *
 *  ===========================================================================
 *  一、整条链的位置
 *
 *    MainActivity (UI)
 *      └─ PlayerController                 ← 普通 Kotlin：切线程 + seek 状态机
 *           └─ PlayerNative.xxx()          ← external 声明（PlayerNative.kt）
 *                └─ 【本文件】Java_..._PlayerNative_xxx()   ← C++ 从这开始
 *                     ├─ op_xxx(g_engine.player)            ← op-SDK 的 C 接口
 *                     ├─ g_engine.renderer（视频：Surface → EGL → GLES）
 *                     └─ g_engine.audio   （音频：op_audio_read → AudioTrack）
 *
 *  符号名规则：Java_ + 包名 + 类名 + 方法名（点换下划线）
 *      Java_com_example_oplayer_player_PlayerNative_play
 *  方法名自身若含下划线，要写成 "_1"（本文件没有这种）。
 *
 *  ===========================================================================
 *  二、和 Qt 壳的核心差别：指针不出 C++
 *
 *    Qt:       op_player* p = op_create();  op_play(p);
 *    Android:  指针存在 g_engine.player 里；PlayerNative.play() 没有参数，
 *              本文件自己取：op_play(g_engine.player);
 *
 *    原因：JNI 的参数类型里没有"指针"，只能当 jlong 传（那要改 Kotlin 契约）。
 *    当前设计 = 单实例，指针常驻 C++，所有 JNI 方法都是"无参取指针"。
 *
 *  ===========================================================================
 *  三、三条铁律（漏一条就是崩溃 / 泄漏 / 死锁）
 *
 *    1. 【线程】SDK 回调跑在它自己的线程上，不是 Java 线程。
 *       要在回调里调 Java，必须 getEnv()：GetEnv 失败就 AttachCurrentThread，
 *       并在该线程退出时 Detach（用 pthread_key 的析构函数自动做，见 detachThread）。
 *       本文件涉及的线程：
 *         - SDK 消息循环线程   → onEventCb
 *         - SDK 解码/渲染线程  → onVideoCb
 *         - 任意 SDK 线程      → onLogCb
 *         - AudioSink 的音频线程 → 它自己 attach/detach
 *
 *    2. 【引用】listener / AudioTrack 这类要跨 JNI 调用存活的 Java 对象，
 *       必须 NewGlobalRef；不再用时 DeleteGlobalRef。
 *       只存在一次调用里的东西用局部引用即可（函数返回自动释放）。
 *
 *    3. 【帧的内存】op_frame 的 data **只在回调期间有效**。
 *       要延后使用只能当场 memcpy（VideoRenderer::pushFrame 就是干这个的），
 *       或者 op_frame_clone。绝对不能把 frame->data 存起来下次用。
 *
 *  ===========================================================================
 *  四、回调里绝对不能做的事
 *
 *    - 阻塞：sleep / 等锁 / 等 Surface 尺寸 —— 会拖死 SDK 的解码线程
 *    - 调 op_stop / op_destroy / op_seek —— 自己等自己，直接死锁
 *    - 抛了 Java 异常还继续调 JNI —— 行为未定义，必须 clearException()
 *
 *  ===========================================================================
 *  五、锁的使用（只在"生命周期"相关处加锁）
 *
 *    g_engine.mutex 保护 init / destroy / open 这几个"会换指针"的操作，
 *    防止一个线程 destroy 的同时另一个线程在 open。
 *    回调函数**刻意不加锁**（只读 atomic alive + 裸指针），因为 op_destroy
 *    会 join 回调线程 —— 回调里再去抢 destroy 持有的锁就是死锁。
 * ========================================================================== */

#define TAG "OPlayerJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

/** 进程级 JavaVM，JNI_OnLoad 时保存，回调线程靠它 Attach */
JavaVM* g_vm = nullptr;

/** 标记"本线程由我们 attach 过"，线程退出时自动 detach */
pthread_key_t g_envKey;
pthread_once_t g_envOnce = PTHREAD_ONCE_INIT;

/** 线程析构：只有我们 attach 过的线程才会走到这里 */
void detachThread(void* /*unused*/) {
    if (g_vm) {
        g_vm->DetachCurrentThread();
    }
}

/** 只初始化一次 pthread_key */
void makeEnvKey() {
    pthread_key_create(&g_envKey, detachThread);
}

/**
 * 取当前线程的 JNIEnv。
 *
 * 两种情形：
 *   - Java 线程（UI 线程调进来的）：GetEnv 直接成功
 *   - SDK 自己创建的线程（回调）：GetEnv 失败 → AttachCurrentThread，
 *     并 pthread_setspecific 打标记，线程退出时由 detachThread 收尾
 *
 * ⚠ 返回值不要缓存到全局：JNIEnv 是**线程私有**的。
 */
JNIEnv* getEnv(JavaVM* vm) {
    if (!vm) return nullptr;
    pthread_once(&g_envOnce, makeEnvKey);

    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) {
        return env;   // 已经是附着过的线程
    }
    if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
    // 打上标记，线程退出时自动 Detach（重复 set 同一个值无害）
    pthread_setspecific(g_envKey, reinterpret_cast<void*>(1));
    return env;
}

/**
 * 整个播放器的状态。Qt 壳里这些是 Player 对象的成员；JNI 里没有对象可挂，
 * 所以用全局单例 —— 这也是"单实例播放器"这个设计的物理体现。
 */
struct Engine {
    std::mutex mutex;              // 只保护 init/destroy/open 这类换指针的操作

    op_player* player = nullptr;   // 就是 Qt 里那个 op_player* p
    jobject listener = nullptr;    // Kotlin 的 Listener（全局引用！）
    jmethodID onEvent = nullptr;   // 缓存的 onEvent 方法 ID

    std::atomic<bool> alive{false};// false = 正在/已经销毁，回调应立即早退

    VideoRenderer renderer;        // 视频出口（自己一条线程）
    AudioSink audio;               // 音频出口（自己一条线程）
};

Engine g_engine;

/** JNI 调用抛了异常之后必须清掉，否则后续 JNI 调用行为未定义 */
void clearException(JNIEnv* env) {
    if (env->ExceptionCheck()) env->ExceptionClear();
}

/**
 * 把事件转成 Java 调用。
 *
 * ⚠ 运行在 SDK 的回调线程上，禁止阻塞、禁止在里面调 op_stop/op_destroy。
 */
void notifyEvent(JNIEnv* env, jint type, jint state, jint code,
                 jlong positionMs, jlong durationMs,
                 jint width, jint height,
                 jboolean hasVideo, jboolean hasAudio,
                 jboolean isStream, jboolean isMusic, jboolean isAudioMedia,
                 const char* message) {
    // alive / listener / onEvent 任一为假就丢弃（destroy 已经开始）
    if (!g_engine.alive.load() || !g_engine.listener || !g_engine.onEvent) return;

    // message 是 const char*（UTF-8），转成 Java 字符串；失败就是 null，不会崩
    jstring msg = env->NewStringUTF(message ? message : "");
    env->CallVoidMethod(g_engine.listener, g_engine.onEvent,
                        type, state, code, positionMs, durationMs,
                        width, height, hasVideo, hasAudio,
                        isStream, isMusic, isAudioMedia, msg);
    // 局部引用：不删也会在返回时释放，但事件频率高，及时删更稳
    if (msg) env->DeleteLocalRef(msg);
    clearException(env);
}

/**
 * SDK 事件回调（SDK 消息循环线程）。
 *
 * op_event 是扁平结构，但**只有 type/state/code/position_ms/message**；
 * 文件级属性（时长/宽高/有无音视频）不放在事件里，要另外查 —— 它们在
 * 一次打开期间不变，什么时候查都一样。
 *
 * 这里只为 OPENED 一次性查齐，让 Kotlin 侧能在一个回调里把 UI 状态全设好。
 */
void onEventCb(void* /*user*/, const op_event* ev) {
    if (!ev || !g_engine.alive.load()) return;

    op_player* p = g_engine.player;
    if (!p) return;

    if (ev->type != OP_EVENT_POSITION) {
        // POSITION 约 150ms 一次，全打出来会淹掉 logcat，所以过滤掉
        LOGI("event type=%d state=%d code=%d pos=%lld msg=%s",
             ev->type, ev->state, ev->code,
             static_cast<long long>(ev->position_ms),
             ev->message ? ev->message : "");
    }

    JNIEnv* env = getEnv(g_vm);
    if (!env) return;

    jlong duration = 0;
    jint width = 0, height = 0;
    jboolean hasVideo = JNI_FALSE, hasAudio = JNI_FALSE;
    jboolean isStream = JNI_FALSE, isMusic = JNI_FALSE, isAudioMedia = JNI_FALSE;

    if (ev->type == OP_EVENT_OPENED) {
        // 打开成功这一刻把"整份文件属性"一次问齐
        duration = static_cast<jlong>(op_duration_ms(p));
        width = op_get_width(p);
        height = op_get_height(p);
        hasVideo = op_has_video(p) ? JNI_TRUE : JNI_FALSE;
        hasAudio = op_has_audio(p) ? JNI_TRUE : JNI_FALSE;
        isStream = op_is_stream(p) ? JNI_TRUE : JNI_FALSE;
        isMusic = op_is_music(p) ? JNI_TRUE : JNI_FALSE;
        isAudioMedia = op_is_audio_media(p) ? JNI_TRUE : JNI_FALSE;
    }

    notifyEvent(env, ev->type, ev->state, ev->code,
                static_cast<jlong>(ev->position_ms), duration,
                width, height, hasVideo, hasAudio,
                isStream, isMusic, isAudioMedia, ev->message);
}

/**
 * SDK 视频帧回调（SDK 解码线程）。
 *
 * ⚠ 帧数据只在本次回调期间有效，所以这里只做一件事：交给渲染器**同步拷走**。
 *   渲染器有自己的缓存和线程，拷完立刻返回，绝不阻塞解码。
 */
void onVideoCb(void* /*user*/, const op_frame* frame) {
    if (!frame || !g_engine.alive.load()) return;
    g_engine.renderer.pushFrame(frame);
}

/**
 * SDK 日志回调（任意 SDK 线程）。
 *
 * 把 SDK 内部日志转到 logcat（tag=OPlayerSDK），排查"为什么没声音/为什么花屏"
 * 全靠它。line 只在回调期间有效，所以直接打印、不保存。
 */
void onLogCb(void* /*user*/, int level, const char* line) {
    int prio = ANDROID_LOG_DEBUG;
    if (level == 1) prio = ANDROID_LOG_INFO;
    else if (level == 2) prio = ANDROID_LOG_WARN;
    else if (level >= 3) prio = ANDROID_LOG_ERROR;
    __android_log_print(prio, "OPlayerSDK", "%s", line ? line : "");
}

/**
 * open 的实际实现。
 *
 * 两种打开方式：
 *   fd >= 0 ：优先走 fd（Android SAF 只能给 fd），path 仅作扩展名提示
 *   fd < 0  ：走 path（本地绝对路径或 rtmp/http URL）
 *
 * ⚠ 不要 close(fd)：它属于 Kotlin 的 ParcelFileDescriptor，而且播放全程
 *   demux 线程都在读它，关早了会 EBADF / 花屏。
 */
jint openImpl(JNIEnv* env, jstring path, jint fd, jlong offset, jlong size) {
    std::lock_guard<std::mutex> lock(g_engine.mutex);
    op_player* p = g_engine.player;
    if (!p) return OP_ERR_NOT_READY;

    std::string pathStr;
    if (path) {
        const char* chars = env->GetStringUTFChars(path, nullptr);
        if (chars) {
            pathStr = chars;          // 立刻拷进 std::string，别留 Java 内存指针
            env->ReleaseStringUTFChars(path, chars);
        }
    }

    op_open_options opt{};
    // path 必须活到 op_open 返回；pathStr 是局部变量，生命周期够
    opt.path = pathStr.empty() ? nullptr : pathStr.c_str();
    opt.fd = fd;
    opt.fd_offset = offset;
    opt.fd_size = size;
    opt.open_timeout_ms = 15000;

    LOGI("open path=%s fd=%d off=%lld size=%lld",
         pathStr.empty() ? "(null)" : pathStr.c_str(), fd,
         static_cast<long long>(offset), static_cast<long long>(size));
    const op_result r = op_open(p, &opt);
    LOGI("open result=%d", static_cast<int>(r));
    return r;
}

/** 取指针的统一入口：为空时返回 false，调用方直接返回默认值 */
inline bool requirePlayer(op_player** out) {
    op_player* p = g_engine.player;
    if (!p) return false;
    *out = p;
    return true;
}

} // namespace

/* =============================================================================
 *  JNI 生命周期
 * ========================================================================== */

/**
 * 库被 System.loadLibrary 时调用一次（在加载它的那个线程上）。
 * 只做一件事：保存 JavaVM —— 回调线程靠它 AttachCurrentThread。
 * 返回值必须是有效的 JNI 版本号，否则加载直接失败。
 */
extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_vm = vm;
    LOGI("JNI_OnLoad");
    return JNI_VERSION_1_6;
}

/* =============================================================================
 *  生命周期
 * ========================================================================== */

/**
 * init(listener)：建播放器 + 注册三路回调 + 起渲染/音频线程。
 *
 * 顺序：
 *   op_create → NewGlobalRef → 查 jmethodID → 注册回调 →
 *   op_set_audio_format（必须在 open 之前）→ 起线程 → alive
 *
 * 注意：
 *   - 重复调用直接返回（单实例设计）
 *   - op_set_audio_format 一定要在第一次 op_open 之前，
 *     否则设备/重采样器要整条链重启才生效
 *   - 音频起不来只影响声音，不影响画面，所以只打日志不返回
 */
extern "C" JNIEXPORT void JNICALL
Java_com_example_oplayer_player_PlayerNative_init(JNIEnv* env, jobject /*thiz*/, jobject listener) {
    std::lock_guard<std::mutex> lock(g_engine.mutex);
    if (g_engine.player) return;      // 已经初始化过（单实例）
    if (!listener) {
        LOGE("init: listener is null");
        return;
    }

    // 1) 查 onEvent 的 jmethodID。签名必须和 PlayerNative.Listener.onEvent 完全一致，
    //    错一个字符就返回 null —— JNI 最经典的错误来源。
    jclass cls = env->GetObjectClass(listener);
    jmethodID onEvent = env->GetMethodID(cls, "onEvent", "(IIIJJIIZZZZZLjava/lang/String;)V");
    env->DeleteLocalRef(cls);
    if (!onEvent) {
        LOGE("init: onEvent not found (signature mismatch?)");
        clearException(env);
        return;
    }

    // 2) 建播放器
    op_player* p = op_create();
    if (!p) {
        LOGE("init: op_create failed");
        return;
    }

    // 3) listener 存成全局引用（局部引用出了这次调用就失效）
    g_engine.listener = env->NewGlobalRef(listener);
    g_engine.onEvent = onEvent;
    g_engine.player = p;
    g_engine.alive.store(true);

    // 4) 注册三路回调。user 传 nullptr，因为状态都在 g_engine 里。
    op_set_event_cb(p, onEventCb, nullptr);
    op_set_video_cb(p, onVideoCb, nullptr);
    op_set_log_cb(p, onLogCb, nullptr);

    // 5) 音频格式必须在 open 之前设
    op_set_audio_format(p, 48000, 2);

    // 6) 起两条线程。渲染线程没有 Surface 也能安全空转。
    g_engine.renderer.start();
    if (!g_engine.audio.start(env, 48000, 2, p)) {
        LOGE("init: audio start failed (will play silently)");
    }

    int32_t major = -1, minor = -1;
    op_version(&major, &minor);
    LOGI("init ok: sdk %d.%d, mobile=%d", major, minor, op_is_mobile());
}

/**
 * destroy()：按"先停生产者，再停消费者，最后销毁内核"的顺序拆。
 *
 *   1. alive = false        → 还没返回的回调立刻早退
 *   2. audio.stop(env)      → join 音频线程（可能正在 op_audio_read）
 *   3. renderer.stop()      → join 渲染线程
 *   4. op_stop + op_destroy → 内核 join 自己的线程
 *   5. DeleteGlobalRef(listener)，指针置 null
 *
 * 反过来做（先 op_destroy 再停线程）就是 use-after-free。
 */
extern "C" JNIEXPORT void JNICALL
Java_com_example_oplayer_player_PlayerNative_destroy(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_engine.mutex);
    g_engine.alive.store(false);

    g_engine.audio.stop(env);     // 内部 join
    g_engine.renderer.stop();     // 内部 join

    if (g_engine.player) {
        op_stop(g_engine.player);
        op_destroy(g_engine.player);   // 内部 join 解码/网络线程
        g_engine.player = nullptr;
    }
    if (g_engine.listener) {
        env->DeleteGlobalRef(g_engine.listener);
        g_engine.listener = nullptr;
    }
    g_engine.onEvent = nullptr;
    LOGI("destroy done");
}

/* =============================================================================
 *  视频表面
 * ========================================================================== */

/**
 * attachSurface(surface, w, h)
 *
 * 流程：Surface(Java) → ANativeWindow(C) → 交给渲染线程 → 立刻 release 本地引用。
 *
 * ⚠ 引用计数：ANativeWindow_fromSurface 返回的引用是"我们的"；
 *   渲染器 attach 时会再 acquire 一份，所以这里必须 release，
 *   否则每换一次 Surface 就泄漏一个 buffer 队列。
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_oplayer_player_PlayerNative_attachSurface(JNIEnv* env, jobject /*thiz*/,
                                                           jobject surface,
                                                           jint width, jint height) {
    if (!surface) {
        // Surface 还没就绪/已销毁：按"解绑"处理，别让渲染器继续画到旧窗口
        g_engine.renderer.detach();
        return JNI_FALSE;
    }
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (!window) {
        LOGE("attachSurface: ANativeWindow_fromSurface failed");
        clearException(env);
        return JNI_FALSE;
    }
    LOGI("attachSurface %dx%d", width, height);
    g_engine.renderer.attach(window, width, height);
    ANativeWindow_release(window);   // 渲染器自己持有一份
    return JNI_TRUE;
}

/** 视口尺寸变化：只改 glViewport，不重建 EGLSurface（否则闪黑） */
extern "C" JNIEXPORT void JNICALL
Java_com_example_oplayer_player_PlayerNative_resizeSurface(JNIEnv* /*env*/, jobject /*thiz*/,
                                                           jint width, jint height) {
    g_engine.renderer.resize(width, height);
}

/**
 * 重绘最后一帧。场景：暂停中旋转屏幕 / 进出全屏。
 * 此时没有新帧进来，画面会黑或比例错，需要渲染线程拿缓存重画一次。
 */
extern "C" JNIEXPORT void JNICALL
Java_com_example_oplayer_player_PlayerNative_refreshSurface(JNIEnv* /*env*/, jobject /*thiz*/,
                                                            jint width, jint height) {
    g_engine.renderer.resize(width, height);
    g_engine.renderer.refresh();
}

/** 解绑：销毁 EGLSurface，但播放器继续活着（音频不受影响） */
extern "C" JNIEXPORT void JNICALL
Java_com_example_oplayer_player_PlayerNative_detachSurface(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_engine.renderer.detach();
}

/* =============================================================================
 *  打开与控制
 * ========================================================================== */

/** open：见 openImpl。返回 0 只表示"受理"，真正成功要等 OPENED 事件 */
extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_open(JNIEnv* env, jobject /*thiz*/, jstring path,
                                                  jint fd, jlong offset, jlong size) {
    return openImpl(env, path, fd, offset, size);
}

/**
 * play：AudioTrack 和内核要一起起。
 * 先起 AudioTrack 再 op_play —— 反过来开头几十毫秒的 PCM 没人收。
 */
extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_play(JNIEnv* env, jobject /*thiz*/) {
    op_player* p = nullptr;
    if (!requirePlayer(&p)) return OP_ERR_NOT_READY;
    g_engine.audio.play(env);
    return op_play(p);
}

/** pause：先停 AudioTrack 再停内核，避免 SDK 继续产 PCM 把缓冲撑满 */
extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_pause(JNIEnv* env, jobject /*thiz*/) {
    op_player* p = nullptr;
    if (!requirePlayer(&p)) return OP_ERR_NOT_READY;
    g_engine.audio.pause(env);
    return op_pause(p);
}

/** stop：暂停 + flush（清设备里的旧 PCM，否则有残音）+ 内核回 IDLE */
extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_stop(JNIEnv* env, jobject /*thiz*/) {
    op_player* p = nullptr;
    if (!requirePlayer(&p)) return OP_ERR_NOT_READY;
    g_engine.audio.pause(env);
    g_engine.audio.flush(env);
    return op_stop(p);
}

/**
 * seek：先把设备里"旧位置"的 PCM 丢掉，再让内核跳。
 *
 * 为什么 pause→flush→play：
 *   AudioTrack 里可能还压着几百毫秒旧音频，不 flush 的话 seek 之后会先听到
 *   "跳之前"的声音，听起来像卡了一下。
 * 注意：seek 是异步的，真正落地会发 OP_EVENT_SEEK_DONE。
 */
extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_seek(JNIEnv* env, jobject /*thiz*/, jlong positionMs) {
    op_player* p = nullptr;
    if (!requirePlayer(&p)) return OP_ERR_NOT_READY;
    g_engine.audio.pause(env);
    g_engine.audio.flush(env);
    g_engine.audio.play(env);
    return op_seek_ms(p, positionMs);
}

/** 倍速：直接用内核的 op_set_speed（协议是 ×10 的整数，10 = 1.0x） */
extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_setSpeed(JNIEnv* /*env*/, jobject /*thiz*/,
                                                      jint speedX10) {
    op_player* p = nullptr;
    if (!requirePlayer(&p)) return OP_ERR_NOT_READY;
    return op_set_speed(p, speedX10);
}

/**
 * 滤镜：不经过 SDK，只为渲染器设一个原子枚举。
 * 暂停状态下也会触发一次重绘，所以切滤镜能立刻看到效果。
 */
extern "C" JNIEXPORT void JNICALL
Java_com_example_oplayer_player_PlayerNative_setFilter(JNIEnv* /*env*/, jobject /*thiz*/,
                                                       jint type) {
    g_engine.renderer.setFilter(type);
}

/* =============================================================================
 *  查询（同步、无阻塞；指针为空时返回 0/false，绝不解引用空指针）
 * ========================================================================== */

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_oplayer_player_PlayerNative_getDuration(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return requirePlayer(&p) ? static_cast<jlong>(op_duration_ms(p)) : 0;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_oplayer_player_PlayerNative_getPosition(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return requirePlayer(&p) ? static_cast<jlong>(op_position_ms(p)) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_getWidth(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return requirePlayer(&p) ? op_get_width(p) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_getHeight(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return requirePlayer(&p) ? op_get_height(p) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_getState(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return requirePlayer(&p) ? op_state_of(p) : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_oplayer_player_PlayerNative_hasVideo(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return (requirePlayer(&p) && op_has_video(p)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_oplayer_player_PlayerNative_hasAudio(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return (requirePlayer(&p) && op_has_audio(p)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_oplayer_player_PlayerNative_isStream(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return (requirePlayer(&p) && op_is_stream(p)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_oplayer_player_PlayerNative_isMusic(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return (requirePlayer(&p) && op_is_music(p)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_oplayer_player_PlayerNative_isAudioMedia(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return (requirePlayer(&p) && op_is_audio_media(p)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_oplayer_player_PlayerNative_getSpeedX10(JNIEnv* /*env*/, jobject /*thiz*/) {
    op_player* p = nullptr;
    return requirePlayer(&p) ? op_get_speedX10(p) : 10;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_oplayer_player_PlayerNative_isMobile(JNIEnv* /*env*/, jobject /*thiz*/) {
    return op_is_mobile() ? JNI_TRUE : JNI_FALSE;
}
