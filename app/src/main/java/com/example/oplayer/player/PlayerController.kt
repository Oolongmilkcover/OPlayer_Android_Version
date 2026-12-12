package com.example.oplayer.player

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface

/* =============================================================================
 *  PlayerController —— 壳和 Native 之间的"中间层"（也是唯一实现 Listener 的人）
 *
 *  它不碰一个字节的 C++，只做三件事：
 *
 *    1. 【挡板】isNativeReady 为 false 时，所有调用原地返回。
 *       native 没编进来时 App 依然能显示界面、弹"未就绪"，而不是一启动就崩。
 *
 *    2. 【搬线程】Native 的回调跑在 SDK 自己的线程上，这里统一
 *       mainHandler.post { ... } 切回主线程，UI 层拿到的回调永远在主线程，
 *       可以放心直接改控件。
 *
 *    3. 【seek 状态机】复刻 Qt / 鸿蒙壳那套"前沿立即生效 + 尾部去抖"：
 *       - 用户连点快进：第一次立刻 seek，后面的只累积，静默 120ms 后再 seek 末次
 *       - seek 期间 UI 进度条"钉住"目标位置，不被中间落点带偏
 *       - seek 可能打断播放，落点后按原状态自动恢复播放
 *
 *  ---------------------------------------------------------------------------
 *  调用关系：
 *
 *    MainActivity ──(open/play/pause/seek/attachSurface…)──▶ PlayerController
 *    PlayerController ──external 方法──▶ PlayerNative ──▶ C++ ──▶ op-SDK
 *    op-SDK ──回调──▶ player_jni.cpp ──▶ PlayerController.onEvent（Native 线程）
 *                                    └─ mainHandler.post ──▶ MainActivity 的 lambda
 *
 *  ---------------------------------------------------------------------------
 *  两个"状态"概念别混：
 *    - Native 里的真实状态：op_state_of()，可能因为缓冲/seek/结束而变化
 *    - 壳里认为的状态：MainActivity 的 playing 变量，用于画图标
 *    两者靠 EVENT_STATE 对齐；seek 期间两者会短暂不一致（故意忽略，见 onEvent）。
 * ========================================================================== */

/**
 * 一次打开期间**不变**的文件属性，对应 op_event OPENED 携带的字段。
 * 变的是 position，不变的是这些（所以单独包一个类，避免到处传 8 个参数）。
 */
class MediaInfo {
    var durationMs: Long = 0
    var width: Int = 0
    var height: Int = 0
    var hasVideo: Boolean = false
    var hasAudio: Boolean = false
    var isStream: Boolean = false
    var isMusic: Boolean = false
    var isAudioMedia: Boolean = false
}

/**
 * 播放器控制器：包装 [PlayerNative]，并复刻鸿蒙壳的 seek 状态机
 * （前沿立即生效 + 尾部去抖、串行化、进度条钉住目标、落点校正）。
 *
 * 所有回调都会被切回主线程，UI 层可以放心直接改控件。
 *
 * ⚠ 这个类实现了 [PlayerNative.Listener]：`init()` 里把 `this` 传给 native，
 *   native 会 NewGlobalRef 存住它，之后从自己的线程调 [onEvent]。
 *   所以：**不要**让 Activity 直接持有 Controller 之外的生命周期假设，
 *   release() 之后一定要让 UI 别再调它。
 */
class PlayerController : PlayerNative.Listener {

    /* ---------------------------------------------------------------- 对外回调
     * 这些 lambda 由 MainActivity 在 setupController() 里赋值。
     * 全部在主线程被调用（onEvent 里已经 post 过），可以直接碰控件。
     */
    var onOpened: (MediaInfo) -> Unit = {}
    var onCompleted: () -> Unit = {}
    var onError: (String) -> Unit = {}
    var onDisplay: (Long) -> Unit = {}
    var onState: (Int) -> Unit = {}

    /** 所有 Native 回调都要 post 到它上面执行（主线程 Looper） */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Native 层是否就绪；未实现 JNI 时为 false，UI 仍可正常展示 */
    var isNativeReady: Boolean = false
        private set

    /* ---------------------------------------------------------------- 播放状态
     * initialized：是否已经成功打开过一个片源（OPENED 之后才 true）
     * streamMode ：是否网络流。流媒体不能 seek、不能变速、没有总时长
     * speed      ：当前倍速（1.0 = 正常），以 SDK 回报的为准，不在本地瞎猜
     */
    private var initialized = false
    private var streamMode = false
    private var speed = 1.0

    /** 最近一次知道的播放位置 / 总时长（ms） */
    private var positionMs = 0L
    private var durationMs = 0L

    /* ------------------------------------------------------------ seek 状态机
     * 这一组字段全是"记忆"，用来解决"异步 seek 跟不上连续按键"的问题：
     *
     *   canSeek         本次 seek 是否已落地。false = 还在飞，新请求先缓存
     *   canSeekUntil    超时兜底：SEEK_DONE 万一丢了，到点自动解锁，防止永久卡死
     *   pendingSeekMs   等待中的目标（<0 表示没有）；落地后会立刻再发一次
     *   seekTargetMs    进度条"钉住"的位置，避免中间落点把 UI 带偏
     *   seekHoldUntil   钉住的有效期（超过就允许真实位置接管）
     *   seekActiveUntil 用户连续操作的窗口；窗口内不按落点校正 UI
     *   dragging        用户正在拖进度条（拖动期间不刷 UI，避免手指打架）
     *   timer           尾部去抖用的 Runnable（连点时不断重置）
     *   seekChainActive 当前是否处于"一串 seek"中（用于恢复播放状态）
     *   resumeAfterSeek 这串 seek 开始前是否在播放；落点后据此决定要不要续播
     */
    private var canSeek = true
    private var canSeekUntil = 0L
    private var pendingSeekMs = -1L
    private var seekTargetMs = -1L
    private var seekHoldUntil = 0L
    private var seekActiveUntil = 0L
    private var dragging = false
    private var timer: Runnable? = null
    // seek 不靠暂停实现，但 op_seek_ms 可能打断播放：记下原状态，SEEK_DONE 后恢复
    private var seekChainActive = false
    private var resumeAfterSeek = false

    /**
     * 初始化：加载 .so → op_create + 注册回调。
     * 失败不抛异常（load() 已 catch），只是 isNativeReady 保持 false，
     * 后续所有控制调用都会变成"什么都不做"，UI 靠 native_not_ready 提示。
     */
    fun init() {
        if (!PlayerNative.load()) return
        isNativeReady = try {
            PlayerNative.init(this)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "PlayerNative.init failed", t)
            false
        }
    }

    /**
     * 释放：先停（清 onDisplay 定时器）→ 再 op_destroy。
     * native 会 join 内部线程，返回后不会再有回调；所以之后把 isNativeReady 置 false，
     * UI 即使还有一次点击也不会落到已释放的指针上。
     */
    fun release() {
        clearTimer()
        initialized = false
        streamMode = false
        if (isNativeReady) {
            try {
                PlayerNative.destroy()
            } catch (t: Throwable) {
                Log.e(TAG, "PlayerNative.destroy failed", t)
            }
            isNativeReady = false
        }
    }

    /* ------------------------------------------------------------ 表面
     * 这四个方法和"播放"是正交的：Surface 没了（Activity 退到后台、进全屏重建）
     * 不代表播放器要停——音频可以继续走。所以它们是 attach/detach，不是 start/stop。
     */

    /**
     * 绑定渲染目标。返回 false = EGL 建失败或 native 未就绪（壳会保持黑屏）。
     * 由 SurfaceHolder.Callback.surfaceCreated 调用。
     */
    fun attachSurface(surface: Surface, width: Int, height: Int): Boolean {
        if (!isNativeReady) return false
        return PlayerNative.attachSurface(surface, width, height)
    }

    /** 视口尺寸变化：只改视口，别重建 EGL（重建会闪黑） */
    fun resizeSurface(width: Int, height: Int) {
        if (isNativeReady) PlayerNative.resizeSurface(width, height)
    }

    /** 尺寸变化后主动重建渲染表面并重绘最后一帧（暂停时也能立刻恢复正确比例） */
    fun refreshSurface(width: Int, height: Int) {
        if (isNativeReady) PlayerNative.refreshSurface(width, height)
    }

    fun detachSurface() {
        if (isNativeReady) PlayerNative.detachSurface()
    }

    /* ------------------------------------------------------------ 打开 / 控制 */

    /**
     * 打开片源。**异步**：返回 0 只代表"受理了"，
     * 真正的打开成功要等 EVENT_OPENED（见 handleOpened）。
     *
     * @param path 文件名或 URL；fd >= 0 时只用来猜扩展名
     * @param fd   SAF 拿到的文件描述符，-1 表示用 path；**所有权归调用方**
     * @return op_result，0 = 成功受理；非 0 直接当错误码展示
     */
    fun open(path: String, fd: Int): Int {
        if (!isNativeReady) return OP_ERR_NOT_READY
        return PlayerNative.open(path, fd, 0, 0)
    }

    /**
     * 播放。注意它要求已经 OPENED（initialized == true），
     * 否则 SDK 会返回错误码，壳里表现为图标闪一下又回来。
     */
    fun play() {
        if (!initialized) return
        PlayerNative.play()
    }

    /** 暂停：用户主动暂停 → 取消"seek 结束后自动续播"，否则点暂停又自己播起来 */
    fun pause() {
        if (!initialized) return
        // 用户明确暂停：取消 seek 完成后的恢复播放
        seekChainActive = false
        resumeAfterSeek = false
        PlayerNative.pause()
    }

    /**
     * 停止：核回到 IDLE，指针仍可复用（能接着 open 下一个）。
     * 这里把壳里的状态一起清干净（进度归零、seek 状态复位），
     * 否则下次 open 会带着上一片的进度条。
     */
    fun stop() {
        if (isNativeReady) PlayerNative.stop()
        initialized = false
        streamMode = false
        durationMs = 0
        positionMs = 0
        resetSeekState()
        onDisplay(0)
    }

    /** 滤镜只影响渲染，不影响解码/播放，所以随时可调，流媒体也能用 */
    fun setFilter(type: Int) {
        if (isNativeReady) PlayerNative.setFilter(type)
    }

    /**
     * 变速：以 SDK 回报值为准（本地不硬算）。
     * 原因：流媒体会被内核强制回 1.0，本地算出来的值会骗 UI。
     *
     * @param delta 增量（如 +0.1 / -0.1），结果夹在 0.5x ~ 2.0x
     * @return 实际生效的倍速（可能被夹住或被 SDK 改写）
     */
    fun changeSpeed(delta: Double): Double {
        if (streamMode || !isNativeReady) return speed
        val base = if (speed > 0) speed else 1.0
        var next = base + delta
        if (next < 0.5) next = 0.5
        if (next > 2.0) next = 2.0
        // 协议是"倍速 ×10"的整数
        PlayerNative.setSpeed(Math.round(next * 10).toInt())
        val reported = PlayerNative.getSpeedX10() / 10.0
        speed = if (reported > 0) reported else next
        return speed
    }

    fun getSpeed(): Double = speed

    /* ------------------------------------------------------------ 快进 / 快退
     *
     * 为什么不能"每按一次就调一次 op_seek_ms"：
     *   seek 是异步的，连续按 5 次会发 5 个请求，SDK 排队执行 → 进度条乱跳、
     *   声音卡顿、最后停在哪也不好说。所以这里做两级节流：
     *
     *   ┌ 第一下：队列为空 → 立刻 postSeek（用户感觉"一按就动"）
     *   └ 后续几下：只累积到 pendingSeekMs，并用 120ms 的 timer 去抖，
     *               静默后把"最后一击"的目标发出去
     *
     * 另外两个保护：
     *   - canSeek == false（上一次还没落地）：新请求只缓存，等 SEEK_DONE 再发
     *   - 超时兜底：SEEK_DONE 万一丢了，SEEK_LOCK_TIMEOUT_MS 后自动解锁
     */

    fun fastForward() {
        queueSeekBy(SEEK_STEP_MS)
    }

    fun rewind() {
        queueSeekBy(-SEEK_STEP_MS)
    }

    /**
     * 相对当前位置跳 deltaMs（负数=快退）。
     *
     * @param deltaMs 步长，正负决定方向
     */
    private fun queueSeekBy(deltaMs: Long) {
        if (!initialized || streamMode) return

        // 即使这次因为"上一次 seek 还没落地"被丢弃，也要记下用户还在连续操作
        seekActiveUntil = System.currentTimeMillis() + SEEK_ACTIVE_WINDOW_MS
        if (!canSeek) return

        val total = durationMs
        if (total <= 0) return

        // 基准位置：优先用"还没发出去的目标"，其次"UI 钉住的位置"，
        // 最后才用真实 position —— 否则连点时每次都在旧位置上加，会原地打转
        val base = when {
            pendingSeekMs >= 0 -> pendingSeekMs
            seekTargetMs >= 0 -> seekTargetMs
            else -> positionMs
        }
        var target = base + deltaMs
        if (target < 0) target = 0
        if (target > total) target = total

        display(target)

        if (timer == null) {
            // 前沿：这一串按键的第一次立即生效
            pendingSeekMs = -1
            postSeek(target)
        } else {
            // 后续按键：只累积，静默后再 seek 末次
            pendingSeekMs = target
            pin(target)
        }

        // 重置去抖定时器（连点时会被不断推迟）
        timer?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            timer = null
            val pending = pendingSeekMs
            pendingSeekMs = -1
            if (dragging) return@Runnable
            if (pending >= 0) {
                if (canSeek) {
                    postSeek(pending)
                } else {
                    // 上一次还没落地：先存着，等 SEEK_DONE 里再发
                    pendingSeekMs = pending
                }
            }
        }
        timer = runnable
        mainHandler.postDelayed(runnable, SEEK_DEBOUNCE_MS)
    }

    /**
     * 真正发出 seek。
     *
     * 这里**不 pause**：故意让 SDK 自己处理（pause 会让画面顿一下，体验差），
     * 但因此要记住"原本在播吗"，落点后 [finishSeekChain] 负责补回播放状态。
     */
    private fun postSeek(targetMs: Long) {
        if (!isNativeReady) return
        display(targetMs)
        pin(targetMs)

        // 直接调 seek，不额外 pause；只记住原本是否在播，SEEK_DONE 后据它恢复
        resumeAfterSeek =
            if (seekChainActive) resumeAfterSeek
            else (PlayerNative.getState() == PlayerNative.STATE_PLAYING)
        seekChainActive = true

        // 上锁：落地前不再发新的 seek（新请求进 pendingSeekMs）
        canSeek = false
        canSeekUntil = System.currentTimeMillis() + SEEK_LOCK_TIMEOUT_MS
        PlayerNative.seek(targetMs)
    }

    /** 一串 seek 结束（落地或超时）：如果原本在播，把 seek 打断的播放状态补回来 */
    private fun finishSeekChain() {
        if (!seekChainActive) return
        seekChainActive = false
        if (!resumeAfterSeek) return
        resumeAfterSeek = false
        if (PlayerNative.getState() != PlayerNative.STATE_PLAYING) {
            PlayerNative.play()
        }
    }

    /**
     * 把 UI 进度条"钉"在 targetMs 上 SEEK_UI_HOLD_MS 毫秒。
     * 作用：seek 落地前后会有一串旧位置的 POSITION 事件涌进来，
     *      不钉住的话进度条会先倒退再跳，看起来像 bug。
     */
    private fun pin(targetMs: Long) {
        val now = System.currentTimeMillis()
        seekTargetMs = targetMs
        seekHoldUntil = now + SEEK_UI_HOLD_MS
        seekActiveUntil = now + SEEK_ACTIVE_WINDOW_MS
    }

    /** 统一出口：拖动进度条时不要抢 UI（手指在控制位置） */
    private fun display(ms: Long) {
        if (dragging) return
        onDisplay(ms)
    }

    /* ------------------------------------------------------------ 进度条拖动
     *
     * 拖动期间（dragging = true）故意**不刷新**进度条，也不发 seek：
     * 手指在控制位置，SDK 的 POSITION 事件一进来就会跟手指打架。
     * 松手（onSliderEnd）才发一次 seek。
     */

    fun onSliderBegin() {
        dragging = true
    }

    /** 拖动中：只更新 UI（这里绕过 display() 的 dragging 判断，直接给回调） */
    fun onSliderMoving(ms: Long) {
        onDisplay(ms)
    }

    /** 松手：取消去抖计时（避免和滑动冲突），然后发一次 seek */
    fun onSliderEnd(ms: Long) {
        dragging = false
        if (!initialized) return

        clearTimer()
        pendingSeekMs = -1

        if (canSeek) {
            postSeek(ms)
        } else {
            // 上一次还在飞：存起来，等 SEEK_DONE 自动接着发
            pendingSeekMs = ms
            display(ms)
            pin(ms)
        }
    }

    /* ------------------------------------------------------------ 事件分发
     *
     * ⚠ 这个函数跑在 **SDK 的回调线程**上，不是主线程！
     *   所以第一件事就是 mainHandler.post { ... }，之后所有状态机代码才在
     *   主线程串行执行（否则 positionMs 等字段会被多线程踩）。
     *
     * 事件类型（对应 PlayerNative.EVENT_*）：
     *   OPENED    打开成功，带时长/宽高/音视频标志 → handleOpened
     *   POSITION  高频进度 → handlePosition（只刷 UI，顺便做 seek 落点校正）
     *   STATE     播放/暂停/停止/结束 → 直接转给 UI
     *   SEEK_DONE seek 落地 → 解锁、补发 pending、恢复播放状态
     *   COMPLETED 播完 → 交给 UI 决定"放下一集还是停"
     *   ERROR     出错 → 转成文本给 UI
     */

    override fun onEvent(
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
    ) {
        // Native 回调线程 → 主线程，状态机只在 UI 线程跑
        mainHandler.post {
            when (type) {
                PlayerNative.EVENT_OPENED -> handleOpened(
                    durationMs, width, height, hasVideo, hasAudio,
                    isStream, isMusic, isAudioMedia,
                )

                PlayerNative.EVENT_POSITION -> handlePosition(positionMs)

                PlayerNative.EVENT_STATE -> {
                    // seek 期间可能临时暂停，别让播放图标跟着闪一下
                    if (!(seekChainActive && state == PlayerNative.STATE_PAUSED)) {
                        onState(state)
                    }
                }

                PlayerNative.EVENT_SEEK_DONE -> handleSeekDone(positionMs)

                PlayerNative.EVENT_COMPLETED -> onCompleted()

                PlayerNative.EVENT_ERROR -> onError(message.ifEmpty { "未知错误" })

                else -> Unit
            }
        }
    }

    /**
     * 打开成功后的收尾。这是整个壳里信息最全的时刻——OPENED 一次带齐
     * 时长/宽高/有无音视频/是否流/是否音乐，之后这些值都不会再变。
     *
     * 关键动作：
     *   - 记下 durationMs（进度条 max 靠它）
     *   - 判断 streamMode（决定能不能 seek / 变速）
     *   - 重置 seek 状态（换片源后上一片的 seek 状态必须清掉）
     *   - 以 SDK 回报的倍速为准（换片可能被强制回 1.0）
     *   - **自动开播**（和 Qt / 鸿蒙壳行为一致）
     */
    private fun handleOpened(
        duration: Long,
        width: Int,
        height: Int,
        hasVideo: Boolean,
        hasAudio: Boolean,
        isStream: Boolean,
        isMusic: Boolean,
        isAudioMedia: Boolean,
    ) {
        val info = MediaInfo().apply {
            durationMs = duration
            this.width = width
            this.height = height
            this.hasVideo = hasVideo
            this.hasAudio = hasAudio
            this.isStream = isStream
            this.isMusic = isMusic
            this.isAudioMedia = isAudioMedia
        }

        durationMs = info.durationMs
        positionMs = 0
        initialized = true
        streamMode = info.isStream
        resetSeekState()
        onDisplay(0)

        // 换片源后以 SDK 的当前倍速为准（流媒体会被内核强制回 1.0）
        speed = PlayerNative.getSpeedX10() / 10.0
        if (speed <= 0) speed = 1.0

        // 与鸿蒙壳一致：打开成功、首帧就绪后自动开播
        PlayerNative.play()
        onOpened(info)
    }

    /**
     * 高频进度事件。注意它做了三件事，不只是刷数字：
     *
     *   1. 落点校正：seek 目标还没到（且钉住未过期）就先不接管 UI，
     *      免得进度条从目标位置弹回旧位置
     *   2. 超时兜底：SEEK_DONE 丢了也能在 2 秒后解锁 canSeek，防止永久卡死
     *   3. 正常刷新进度条
     */
    private fun handlePosition(position: Long) {
        positionMs = position
        val now = System.currentTimeMillis()

        if (seekTargetMs >= 0) {
            val diff = kotlin.math.abs(position - seekTargetMs)
            val landed = diff <= SEEK_LAND_TOLERANCE_MS
            if (!landed && now < seekHoldUntil) return
            seekTargetMs = -1
            seekHoldUntil = 0
        }

        // 兜底：SEEK_DONE 丢了也不能把快进/快退永久锁死
        if (!canSeek && now >= canSeekUntil) {
            canSeek = true
            finishSeekChain()
        }

        display(position)
    }

    /**
     * seek 落地。这是解锁的唯一"正规"入口，顺序很重要：
     *   1. 解锁 canSeek
     *   2. 如果还有排队的 pendingSeekMs → 立刻发出去（连点的末次），直接 return
     *      （注意：这里 return 之前不能忘记状态已经恢复，所以 finishSeekChain
     *        放在最后单独处理，见下面）
     *   3. 恢复原播放状态
     *   4. 用户还在连续操作（seekActiveUntil 未过）→ 不按落点校正 UI
     *   5. 否则把 UI 钉到真实落点
     */
    private fun handleSeekDone(position: Long) {
        canSeek = true
        canSeekUntil = 0

        if (pendingSeekMs >= 0) {
            val target = pendingSeekMs
            pendingSeekMs = -1
            postSeek(target)
            return
        }

        val now = System.currentTimeMillis()
        positionMs = position

        // 先恢复原播放状态（连续快进时下面会早退，不能漏掉这一步）
        finishSeekChain()

        // 用户还在连续 seek：进度条由按键驱动，别用落点去抖
        if (now < seekActiveUntil) return

        seekTargetMs = position
        seekHoldUntil = now + SEEK_UI_HOLD_MS
        display(position)
    }

    /** 换片源 / stop 时清干净：不清的话上一片的 seek 锁会带过来，表现为"怎么点都不能跳" */
    private fun resetSeekState() {
        clearTimer()
        canSeek = true
        canSeekUntil = 0
        pendingSeekMs = -1
        seekTargetMs = -1
        seekHoldUntil = 0
        seekActiveUntil = 0
        dragging = false
        seekChainActive = false
        resumeAfterSeek = false
    }

    private fun clearTimer() {
        timer?.let { mainHandler.removeCallbacks(it) }
        timer = null
    }

    /**
     * 常量区。这些时间参数是和 Qt / 鸿蒙壳对齐过的，改之前先想清楚：
     * 调小 → 反应快但更容易丢按键；调大 → 稳但手感迟钝。
     */
    private companion object {
        const val TAG = "PlayerController"

        /** 本地约定：native 未就绪时的"假错误码"，不来自 SDK */
        const val OP_ERR_NOT_READY = -5

        // seek 相关常量与 Qt / 鸿蒙壳保持一致

        /** 快进/快退步长：5 秒 */
        const val SEEK_STEP_MS = 5000L

        /** 尾部去抖窗口：连点后静默这么久才发"末次目标" */
        const val SEEK_DEBOUNCE_MS = 120L

        /** 进度条钉住时长：期间不被旧位置的 POSITION 事件带偏 */
        const val SEEK_UI_HOLD_MS = 1500L

        /** 落点判定容差：位置与目标差在 1 秒内就算"到了" */
        const val SEEK_LAND_TOLERANCE_MS = 1000L

        /** seek 锁超时：SEEK_DONE 丢失时靠它自动解锁，避免永久卡住 */
        const val SEEK_LOCK_TIMEOUT_MS = 2000L

        /** 连续操作判定窗口：这段时间内的按键算"同一串" */
        const val SEEK_ACTIVE_WINDOW_MS = 1200L
    }
}
