#include "audio_sink.h"

#include <android/log.h>

#include <algorithm>
#include <chrono>

#define TAG "OPlayerAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
// 这些常量对应 android.media.AudioManager / AudioFormat / AudioTrack 里的静态字段值。
// 直接写数值是因为：从 C++ 去 FindClass("android/media/AudioManager") 取静态字段
// 要来回十几次 JNI 调用，而这三个值几十年来没变过。
constexpr int kStreamMusic = 3;        // AudioManager.STREAM_MUSIC
constexpr int kChannelOutStereo = 12;  // AudioFormat.CHANNEL_OUT_STEREO
constexpr int kChannelOutMono = 4;     // AudioFormat.CHANNEL_OUT_MONO
constexpr int kEncodingPcm16 = 2;      // AudioFormat.ENCODING_PCM_16BIT
constexpr int kModeStream = 1;         // AudioTrack.MODE_STREAM
} // namespace

AudioSink::AudioSink() = default;

// 析构不释放 AudioTrack：那需要 JNIEnv，而析构可能发生在随便哪个线程。
// 约定是"谁 start 谁 stop"，由 JNI 的 destroy 负责。
AudioSink::~AudioSink() = default;

bool AudioSink::start(JNIEnv* env, int sampleRate, int channels, op_player* player) {
    if (!env || !player) return false;
    stop(env);   // 先清理上一次的（重复 init 也安全）

    player_ = player;
    sampleRate_ = sampleRate > 0 ? sampleRate : 48000;
    channels_ = channels > 0 ? channels : 2;
    frameBytes_ = channels_ * 2;      // 16bit PCM：每声道 2 字节

    jclass trackClass = env->FindClass("android/media/AudioTrack");
    if (!trackClass) {
        LOGE("FindClass(AudioTrack) failed");
        return false;
    }

    // 1) 问系统"最小缓冲"是多少。太小会欠载（咔咔声），所以下面乘 2 再兜个底。
    const int channelMask = channels_ == 1 ? kChannelOutMono : kChannelOutStereo;
    jmethodID minBuf = env->GetStaticMethodID(trackClass, "getMinBufferSize", "(III)I");
    int minBytes = minBuf ? env->CallStaticIntMethod(trackClass, minBuf,
                                                     sampleRate_, channelMask, kEncodingPcm16) : 0;
    if (minBytes < 0) minBytes = 0;
    bufferSize_ = std::max(minBytes * 2, 16384);

    // 2) 构造 AudioTrack。注意是 **6 个参数**的版本：
    //    (streamType, sampleRate, channelConfig, audioFormat, bufferSizeInBytes, mode)
    //    只有 5 个参数的那个构造不存在，写错会抛 NoSuchMethodError —— 这是很常见的坑。
    jmethodID ctor = env->GetMethodID(trackClass, "<init>", "(IIIIII)V");
    if (!ctor) {
        LOGE("AudioTrack ctor not found");
        env->DeleteLocalRef(trackClass);
        return false;
    }
    jobject track = env->NewObject(trackClass, ctor, kStreamMusic, sampleRate_,
                                   channelMask, kEncodingPcm16, bufferSize_, kModeStream);
    if (!track || env->ExceptionCheck()) {
        env->ExceptionClear();          // 构造失败会挂一个异常，必须清掉才能继续调 JNI
        LOGE("AudioTrack create failed");
        env->DeleteLocalRef(trackClass);
        return false;
    }

    // 3) 把后面要反复调的方法 ID 全部缓存下来（每帧查一次太慢）
    write_ = env->GetMethodID(trackClass, "write", "([BII)I");
    playId_ = env->GetMethodID(trackClass, "play", "()V");
    pauseId_ = env->GetMethodID(trackClass, "pause", "()V");
    flushId_ = env->GetMethodID(trackClass, "flush", "()V");
    releaseId_ = env->GetMethodID(trackClass, "release", "()V");
    headPosId_ = env->GetMethodID(trackClass, "getPlaybackHeadPosition", "()I");
    if (!write_ || !playId_ || !pauseId_ || !flushId_ || !releaseId_ || !headPosId_) {
        LOGE("AudioTrack methods missing");
        env->DeleteLocalRef(track);
        env->DeleteLocalRef(trackClass);
        return false;
    }

    // 4) 存成全局引用：本地引用只在当前 JNI 调用期间有效，而音频线程要用很久
    track_ = env->NewGlobalRef(track);
    env->DeleteLocalRef(track);
    env->DeleteLocalRef(trackClass);
    if (!track_) return false;

    // 5) 记住 JavaVM：音频线程要用它 AttachCurrentThread
    env->GetJavaVM(&vm_);

    pcm_.resize(16384);
    writtenFrames_ = 0;
    lastPendingMs_ = 0;
    exit_.store(false);
    playing_.store(false);
    running_.store(true);
    thread_ = std::thread([this] { run(); });

    LOGI("AudioTrack ready: %d Hz, %d ch, buffer=%d bytes", sampleRate_, channels_, bufferSize_);
    return true;
}

void AudioSink::stop(JNIEnv* env) {
    // exchange 保证只停一次（重复调 stop 直接返回）
    if (!running_.exchange(false)) {
        return;
    }
    exit_.store(true);
    playing_.store(false);
    if (thread_.joinable()) thread_.join();   // 等线程退出，之后才能安全 release

    if (env && track_) {
        env->CallVoidMethod(track_, releaseId_);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteGlobalRef(track_);         // 全局引用必须自己删，否则泄漏
    }
    track_ = nullptr;
    vm_ = nullptr;
    player_ = nullptr;
}

void AudioSink::play(JNIEnv* env) {
    if (!env || !track_) return;
    LOGI("AudioTrack play");
    env->CallVoidMethod(track_, playId_);
    if (env->ExceptionCheck()) env->ExceptionClear();
    // 先让 AudioTrack 开始"要数据"，音频线程才会去 pull
    playing_.store(true);
}

void AudioSink::pause(JNIEnv* env) {
    if (!env || !track_) return;
    // 先置 false 再调 pause：避免音频线程在这中间又写进去一块
    playing_.store(false);
    env->CallVoidMethod(track_, pauseId_);
    if (env->ExceptionCheck()) env->ExceptionClear();
}

void AudioSink::flush(JNIEnv* env) {
    if (!env || !track_) return;
    env->CallVoidMethod(track_, flushId_);
    if (env->ExceptionCheck()) env->ExceptionClear();
    // flush 之后设备里的数据没了，积压基准从 0 重新算
    writtenFrames_ = 0;
}

void AudioSink::reportPending(JNIEnv* env) {
    if (!player_ || !track_) return;

    const jint head = env->CallIntMethod(track_, headPosId_);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }

    // getPlaybackHeadPosition() 是 32 位无符号、播久了会回绕。
    // 用 uint32 的"减法溢出"特性直接算差值，天然正确（模 2^32 运算）。
    const uint32_t played = static_cast<uint32_t>(head);
    const uint32_t written = static_cast<uint32_t>(writtenFrames_);
    const int32_t pendingFrames = static_cast<int32_t>(written - played);

    int64_t ms = static_cast<int64_t>(pendingFrames) * 1000 / sampleRate_;
    if (ms < 0) ms = 0;           // flush / 回绕期间的负数一律当 0
    if (ms > 2000) ms = 2000;     // 上限兜底，避免异常值把音频时钟带飞

    // 只在变化时上报：SDK 用"锚点 + 线性外推"，不需要高频
    if (ms != lastPendingMs_) {
        op_audio_set_device_pending_ms(player_, static_cast<int32_t>(ms));
        lastPendingMs_ = ms;
    }
}

void AudioSink::run() {
    // C++ 线程不是 Java 线程，必须先附着到 JVM，否则任何 JNI 调用都会崩。
    JNIEnv* env = nullptr;
    if (!vm_ || vm_->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) {
        LOGE("audio thread attach failed");
        return;
    }

    auto lastReport = std::chrono::steady_clock::now();
    jbyteArray array = env->NewByteArray(16384);

    while (!exit_.load()) {
        // 未播放时只睡，不做任何 JNI 调用（省电，也避免无谓的抖动）
        if (!playing_.load() || !player_ || !array) {
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
            continue;
        }

        // ---- 1. 从 SDK 拉一包 PCM ----
        // 返回值：>0 字节数；0 = 暂时没数据（正常，别忙转）；<0 = 错误码
        const int want = static_cast<int>(pcm_.size());
        const int got = op_audio_read(player_, pcm_.data(), want);
        static bool firstRead = true;
        if (got > 0 && firstRead) {
            firstRead = false;
            LOGI("first pcm read %d bytes", got);
        }

        if (got <= 0) {
            // 没数据就等 2ms 再来。这里不能睡太久，否则音频会断断续续。
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
        } else {
            // ---- 2. 拷进 jbyteArray（JNI 只能传 Java 数组）----
            if (env->GetArrayLength(array) < got) {
                env->DeleteLocalRef(array);
                array = env->NewByteArray(got);
                if (!array) break;
            }
            env->SetByteArrayRegion(array, 0, got,
                                    reinterpret_cast<const jbyte*>(pcm_.data()));

            // ---- 3. 写进 AudioTrack ----
            // MODE_STREAM 下 write 是阻塞的：缓冲满了会卡在这里等设备消费，
            // 正好形成天然的回压（backpressure），不需要我们自己限速。
            const jint written = env->CallIntMethod(track_, write_, array, 0, got);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            } else if (written > 0) {
                writtenFrames_ += written / frameBytes_;
                static bool firstWrite = true;
                if (firstWrite) {
                    firstWrite = false;
                    LOGI("first write %d bytes", written);
                }
            }
        }

        // ---- 4. 每 100ms 报一次"设备积压" ----
        const auto now = std::chrono::steady_clock::now();
        if (now - lastReport > std::chrono::milliseconds(100)) {
            reportPending(env);
            lastReport = now;
        }
    }

    if (array) env->DeleteLocalRef(array);
    // 一定要 detach，否则 JVM 认为这个 native 线程"泄漏"了
    vm_->DetachCurrentThread();
}
