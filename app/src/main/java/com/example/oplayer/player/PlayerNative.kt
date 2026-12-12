package com.example.oplayer.player

import android.util.Log
import android.view.Surface

/**
 * 原生层（liboplayer.so）的 JNI 契约。
 *
 * ## 这个文件是干什么的
 * 它只做一件事：**声明壳能调哪些 native 方法**，一个实现都不写。
 * 每个 `external fun` 都必须在 C++ 里有同名符号：
 *
 * ```
 * Java_com_example_oplayer_player_PlayerNative_<方法名>
 * ```
 *
 * 包名(`com.example.oplayer.player`) + 类名(`PlayerNative`) + 方法名，
 * 下划线连接、点变下划线 —— 一个字符都不能错，错了就是 UnsatisfiedLinkError。
 *
 * ## 指针在哪（和 Qt 的区别）
 * Qt 里是 `op_player* p = op_create(); op_play(p);` —— 指针在你手里。
 * Android 这边 **JNI 没法传指针**，所以 `op_player*` 存在 C++ 侧的一个静态变量里
 * （见 `app/src/main/cpp/player_jni.cpp` 的 `g_engine.player`），
 * 这里的每个方法都是"无参取指针"，由 C++ 自己取来用。
 * 也就是说：**同一时刻只有一个播放实例**，不能同时开两个。
 *
 * ## 三条贯穿全局的规矩（写 C++ 时最容易踩）
 * 1. **线程**：SDK 的事件/视频回调跑在它自己的线程里，不是 UI 线程。
 *    C++ 要先 `AttachCurrentThread` 才能调 Java；Kotlin 侧收到回调后
 *    必须自己 `post` 回主线程（`PlayerController` 已经做了）。
 * 2. **引用**：[Listener] 传进 native 后必须 `NewGlobalRef` 存住，
 *    否则随时可能被 GC 回收；`destroy()` 时再 `DeleteGlobalRef`。
 * 3. **生命周期**：`op_frame`/`op_event` 里的指针**只在回调期间有效**，
 *    不能存起来下次用；要跨线程/延后使用必须 `op_frame_clone`。
 *
 * @see PlayerController 唯一的使用者：把回调切到主线程 + seek 状态机
 */
object PlayerNative {

    private const val TAG = "PlayerNative"

    /* ------------------------------------------------------------------
     * 常量：必须和 op_player.h 里的枚举值一一对应（数值抄错 = 状态永远对不上）
     * ------------------------------------------------------------------ */

    /** op_event_type：打开成功，携带时长/宽高/音视频标志 */
    const val EVENT_OPENED = 1

    /** op_event_type：播放进度（高频，UI 只用来刷进度条） */
    const val EVENT_POSITION = 2

    /** op_event_type：播放状态变化（播放/暂停/停止/结束） */
    const val EVENT_STATE = 3

    /** op_event_type：seek 真正落地（SDK 换到目标位置后才会来） */
    const val EVENT_SEEK_DONE = 4

    /** op_event_type：播放到文件末尾 */
    const val EVENT_COMPLETED = 6

    /** op_event_type：出错，code + message 说明原因 */
    const val EVENT_ERROR = 7

    /** op_state：正在播放 */
    const val STATE_PLAYING = 3

    /** op_state：已暂停（p 仍可复用） */
    const val STATE_PAUSED = 4

    /** op_state：已停止，回到 IDLE */
    const val STATE_STOPPED = 5

    /** op_state：播放到结尾 */
    const val STATE_ENDED = 6

    /**
     * SDK 事件回调。**可能在任意 Native 线程触发**，实现方需要自己切回主线程。
     *
     * 参数顺序是定死的，JNI 签名必须完全一致：
     * ```
     * onEvent(IIIJJIIZZZZZLjava/lang/String;)V
     * ```
     * 顺序：type, state, code, positionMs, durationMs, width, height,
     *       hasVideo, hasAudio, isStream, isMusic, isAudioMedia, message
     */
    interface Listener {
        fun onEvent(
            type: Int,
            state: Int,
            code: Int,
            positionMs: Long,
            durationMs: Long,
            width: Int,
            height: Int,
            hasVideo: Boolean,
            hasAudio: Boolean,
            isStream: Boolean,
            isMusic: Boolean,
            isAudioMedia: Boolean,
            message: String,
        )
    }

    /** 只加载一次：System.loadLibrary 重复调虽然无害，但没必要 */
    @Volatile
    private var loaded = false

    /**
     * 加载 liboplayer.so；未接入 Native 时返回 false，壳仍可正常显示 UI。
     *
     * 注意 `loadLibrary("oplayer")` 只需要写**不带 lib 前缀、不带 .so** 的名字，
     * 系统会自己去 APK 的 `lib/<abi>/liboplayer.so` 找。
     * 它依赖的 libop_sdk.so / libav*.so / libc++_shared.so **不用手动 load**：
     * 动态链接器会顺着 DT_NEEDED 一条条自动加载。
     *
     * 用 try/catch 兜住是因为：native 还没编进来时这里必然抛
     * UnsatisfiedLinkError，而壳应该还能显示界面（现在是纯 UI 模式），
     * 不该一启动就崩。
     */
    fun load(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("oplayer")
            loaded = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "loadLibrary(\"oplayer\") failed", t)
            false
        }
    }

    /* ------------------------------------------------------------ 生命周期 */

    /**
     * 初始化：C++ 里 `op_create()` 建播放器、注册三个回调、存住 listener。
     *
     * ⚠ listener 必须被 `NewGlobalRef` 存进 native 的静态变量，否则随时被回收。
     * ⚠ 只能调一次；重复调会覆盖掉旧的 op_player*（泄漏）。
     * ⚠ 必须在 open 之前调 `op_set_audio_format(p, 48000, 2)`（SDK 的要求）。
     */
    external fun init(listener: Listener)

    /**
     * 释放：C++ 里 `op_destroy()`（内部会 join 所有线程），
     * 再 `DeleteGlobalRef(listener)`，最后把静态指针置 null。
     *
     * ⚠ 返回之后保证**不会再有回调**——但正在执行的回调里不要调它（自己等自己会死锁）。
     * ⚠ 指针置 null 很重要：否则 destroy 后误调 play 会访问已释放内存。
     */
    external fun destroy()

    /* ------------------------------------------------------------ 视频表面 */

    /**
     * 绑定渲染目标：C++ 里 `ANativeWindow_fromSurface(env, surface)` 拿到窗口，
     * 再建 EGLSurface。返回 false 表示建失败（壳会保持黑屏而不是崩）。
     *
     * ⚠ Surface 是 Kotlin 侧的对象，native 拿到 window 后要自己 `ANativeWindow_release`；
     *   换 Surface（旋转/进全屏）时先 detach 旧的再 attach 新的，别泄漏。
     * ⚠ width/height 是当前视口尺寸，用来算等比缩放，不是视频分辨率。
     */
    external fun attachSurface(surface: Surface?, width: Int, height: Int): Boolean

    /**
     * 视口尺寸变了（旋转、分屏、进出全屏）：只改 glViewport / 投影矩阵，
     * **不要重建 EGLSurface 和纹理**（代价大且会闪黑）。
     */
    external fun resizeSurface(width: Int, height: Int)

    /** 尺寸变化（旋转/进出全屏）后主动重绘最后一帧 */
    external fun refreshSurface(width: Int, height: Int)

    /**
     * 解绑渲染目标：释放 EGLSurface / ANativeWindow。
     *
     * ⚠ 只释放"Surface 相关的"，播放器本身继续活着（音频还在走）。
     *   所以它和 destroy() 是两件事。
     */
    external fun detachSurface()

    /* ------------------------------------------------------------ 打开与控制 */

    /**
     * 打开片源。三种调用方式：
     * - 本地文件：`open(null, pfd.fd, 0, 0)` —— fd 优先（SAF 拿到的就是 fd）
     * - 已知路径：`open("/sdcard/a.mp4", -1, 0, 0)`
     * - 网络流：  `open("rtmp://...", -1, 0, 0)`
     *
     * 返回 `op_result`：0 = 受理成功（**不代表已经打开**，要等 EVENT_OPENED）。
     * 非 0 = 立即失败（直接当错误码用，见 `openErrorText`）。
     *
     * ⚠ fd 归 Kotlin 所有：native 只读，**不要 close**，也不要 dup 之后忘了关。
     * ⚠ open 是异步受理：调用返回后旧片源还在播，等 OPENED 事件到了才切换，
     *   所以旧 fd 要等 OPENED 之后再关（MainActivity 的 deferCloseCurrentFile 就是干这个的）。
     * ⚠ path 在 fd >= 0 时只用于猜扩展名，传文件名比传 URI 更干净。
     */
    external fun open(path: String?, fd: Int, offset: Long, size: Long): Int

    /**
     * 开始播放 → `op_play(p)`。返回 op_result。
     * ⚠ 必须在 OPENED 之后调；OPENED 之前调会返回错误码。
     */
    external fun play(): Int

    /** 暂停 → `op_pause(p)`。音频要一起停（AudioTrack.pause），否则声音还在走。 */
    external fun pause(): Int

    /**
     * 停止 → `op_stop(p)`，回到 IDLE，指针仍可复用（可以接着 open 下一个）。
     * ⚠ 先停音频（清空 AudioTrack 缓冲）再 op_stop，否则会有残音。
     */
    external fun stop(): Int

    /**
     * 跳转 → `op_seek_ms(p, ms)`。
     * ⚠ 异步：真正落地后才会来 EVENT_SEEK_DONE。
     * ⚠ 跳转期间可能临时暂停，壳要记住原状态，SEEK_DONE 后恢复（PlayerController 管）。
     * ⚠ 设备里残留的旧 PCM 要清掉，否则 seek 后会先听到旧声音。
     */
    external fun seek(positionMs: Long): Int

    /** 倍速 ×10（5 ~ 20 表示 0.5x ~ 2.0x） */
    external fun setSpeed(speedX10: Int): Int

    /** 滤镜：0 原色 / 1 灰度 / 2 反色 / 3 暖色 / 4 冷色 */
    external fun setFilter(type: Int)

    /* ------------------------------------------------------------ 查询 */

    /** 总时长（ms）。OPENED 事件里也带了一份，这个是随时可查版。 */
    external fun getDuration(): Long

    /** 当前播放位置（ms）。进度条靠 POSITION 事件推，这个用于事件间隙补查。 */
    external fun getPosition(): Long

    /** 视频宽（像素），0 表示无视频 */
    external fun getWidth(): Int

    /** 视频高（像素），0 表示无视频 */
    external fun getHeight(): Int

    /** 当前状态（op_state），和 STATE_* 比较 */
    external fun getState(): Int

    /** 有没有视频轨（决定要不要显示画面/生效滤镜） */
    external fun hasVideo(): Boolean

    /** 有没有音频轨 */
    external fun hasAudio(): Boolean

    /** 是不是网络流（rtmp/http）：流媒体不能 seek、不能变速 */
    external fun isStream(): Boolean

    /** 是不是纯音乐（只有音频、没有画面） */
    external fun isMusic(): Boolean

    /** 是不是"音频类媒体"（决定 UI 用哪种布局） */
    external fun isAudioMedia(): Boolean

    /** 当前倍速 ×10，用于 UI 显示（可能被内核强制改回 10，比如流媒体） */
    external fun getSpeedX10(): Int

    /** 是否是移动端档位（`op_is_mobile()`）：移动端不支持逐帧，用于隐藏按钮 */
    external fun isMobile(): Boolean
}
