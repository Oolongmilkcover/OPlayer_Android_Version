#ifndef OP_AUDIO_SINK_H
#define OP_AUDIO_SINK_H

#include <jni.h>

#include <atomic>
#include <cstdint>
#include <thread>
#include <vector>

#include "op/op_player.h"

/* =============================================================================
 *  AudioSink —— 把 SDK 的"拉模式"音频接到 Android 的 AudioTrack
 *
 *  ## 两边的模型正好相反
 *
 *    op-SDK（拉/pull）           AudioTrack（推/push）
 *    ───────────────            ────────────────
 *    壳开一条线程，反复          壳调 write(byte[],off,len)，
 *    调 op_audio_read() 要数据   它自己决定什么时候真正播
 *
 *  所以本类就是那个"中间人"：一条独立线程里循环
 *      op_audio_read → jbyteArray → AudioTrack.write
 *
 *  ## 为什么用 AudioTrack 而不是 AAudio / OpenSL
 *    - AAudio 要 API 26+，本工程 minSdk 24，用它就得改 minSdk；
 *    - OpenSL ES 已废弃，写法更啰嗦；
 *    - AudioTrack 是三者里最稳的，代价是每块数据过一次 jbyteArray
 *      （48kHz/立体声 16bit ≈ 192KB/s，可以忽略）。
 *
 *  ## 线程模型
 *    UI 线程 / SDK 线程          音频线程（本类自己创建）
 *    ─────────────────          ──────────────────────
 *    start(env)                run():
 *    play/pause/flush  ──────►   循环：op_audio_read → write
 *    stop(env)         ──────►   exit_ = true，join
 *
 *    JNI 注意：音频线程是 **C++ 创建的**，不是 Java 线程，所以第一件事必须
 *    AttachCurrentThread，退出前 DetachCurrentThread，否则 JVM 会报
 *    "Native thread exiting without having called DetachCurrentThread"。
 *
 *  ## 设备积压为什么要报回去
 *    SDK 需要知道"已经交出去、但还没真正出声"的毫秒数，才能算准音频时钟。
 *    不报的话音频时钟会超前 → 视频误判自己落后 → 疯狂丢帧（画面一顿一顿）。
 *    算法：已写帧数 − getPlaybackHeadPosition()，再换算成毫秒。
 * ========================================================================== */

class AudioSink {
public:
    AudioSink();
    ~AudioSink();

    /**
     * 建 AudioTrack 并起音频线程。在 JNI 的 init 里调用（那里有 JNIEnv）。
     *
     * @param env       当前 JNIEnv（只在调用线程用，不能存起来）
     * @param sampleRate 采样率，与 op_set_audio_format 必须一致
     * @param channels   声道数（1 或 2）
     * @param player     op_player*，音频线程用它调 op_audio_read
     * @return false = 建失败（播放会静音但不会崩）
     */
    bool start(JNIEnv* env, int sampleRate, int channels, op_player* player);

    /** 停线程 + release AudioTrack。会 join，返回后没有音频线程了 */
    void stop(JNIEnv* env);

    /** AudioTrack.play()：开始出声。注意它和 op_play 是两件事，要一起调 */
    void play(JNIEnv* env);

    /** AudioTrack.pause()：停止出声，但线程还在跑（只是不再 write） */
    void pause(JNIEnv* env);

    /** AudioTrack.flush()：丢掉设备里还没播的 PCM（seek / stop 前必须清） */
    void flush(JNIEnv* env);

private:
    /** 音频线程主体：attach → 循环读写 → detach */
    void run();

    /** 把"设备里还压着多少毫秒"报给 SDK（每 100ms 一次就够） */
    void reportPending(JNIEnv* env);

    // ---- 线程控制 ----
    std::thread thread_;
    std::atomic<bool> exit_{false};     // true = 让线程退出
    std::atomic<bool> playing_{false};  // false = 暂停中，不去拉数据
    std::atomic<bool> running_{false};  // true = 线程活着

    // ---- Java 侧对象与方法（全部是全局引用/缓存的 ID） ----
    JavaVM* vm_ = nullptr;
    jobject track_ = nullptr;           // AudioTrack 实例（NewGlobalRef）
    jmethodID write_ = nullptr;         // write([BII)I
    jmethodID playId_ = nullptr;        // play()V
    jmethodID pauseId_ = nullptr;       // pause()V
    jmethodID flushId_ = nullptr;       // flush()V
    jmethodID releaseId_ = nullptr;     // release()V
    jmethodID headPosId_ = nullptr;     // getPlaybackHeadPosition()I

    // ---- 音频参数 ----
    op_player* player_ = nullptr;
    int sampleRate_ = 48000;
    int channels_ = 2;
    int frameBytes_ = 4;                // 一帧 = 声道数 × 2 字节（16bit）
    int bufferSize_ = 0;                // AudioTrack 缓冲字节数

    std::vector<uint8_t> pcm_;          // 从 SDK 拉出来的 PCM
    int64_t writtenFrames_ = 0;         // 累计写进去多少帧（用于算积压）
    int64_t lastPendingMs_ = 0;         // 上次上报的值（一样就不重复报）
};

#endif // OP_AUDIO_SINK_H
