package com.example.oplayer

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.oplayer.player.PlayerNative
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/**
 * 端到端 JNI / 音视频冒烟测试（不需要 adb push 任何文件）。
 *
 * 验证的链路：
 *   System.loadLibrary → JNI_OnLoad → op_create → op_set_*_cb → op_open →
 *   OPENED 事件（SDK 线程 → AttachCurrentThread → Kotlin Listener）→
 *   op_play → 位置推进 → op_seek_ms → SEEK_DONE →
 *   （视频）attachSurface → EGL/GLES 收到帧 → setFilter →
 *   stop → op_destroy（join 所有线程）
 *
 * 媒体文件在测试里现生成，写到 App 自己的内部目录（`context.filesDir`）：
 *   - op_test.wav：4 秒 440Hz 正弦波（48kHz / 单声道 / 16bit），手写 RIFF 头
 *   - op_test.mp4：用 MediaCodec 编 30 帧 H.264，再用 MediaMuxer 封成 mp4
 *
 * 为什么不用 adb push：
 *   1. connectedAndroidTest 每次会重装 App，`Android/data/<pkg>` 会被清掉；
 *   2. adb push 进去的文件默认是 `600 shell`，App 进程（不同 uid）读不了，
 *      SDK 里 open() 会直接 EACCES。
 *   自己写进 filesDir 就没这些问题（同 uid，免权限）。
 */
@RunWith(AndroidJUnit4::class)
class PlayerNativeSmokeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** 收集 Native 回调，用来断言"事件真的跨过了 JNI 到了 Kotlin 侧" */
    private class Recorder : PlayerNative.Listener {
        val opened = CountDownLatch(1)
        val seekDone = CountDownLatch(1)

        @Volatile var durationMs = 0L
        @Volatile var width = 0
        @Volatile var height = 0
        @Volatile var hasVideo = false
        @Volatile var hasAudio = false
        @Volatile var lastError = ""
        @Volatile var eventCount = 0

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
            eventCount++
            when (type) {
                PlayerNative.EVENT_OPENED -> {
                    this.durationMs = durationMs
                    this.width = width
                    this.height = height
                    this.hasVideo = hasVideo
                    this.hasAudio = hasAudio
                    opened.countDown()
                }
                PlayerNative.EVENT_SEEK_DONE -> seekDone.countDown()
                PlayerNative.EVENT_ERROR -> lastError = message
            }
        }
    }

    @After
    fun tearDown() {
        runCatching { PlayerNative.stop() }
        runCatching { PlayerNative.destroy() }
    }

    /* ------------------------------------------------------------ 音频 */

    @Test
    fun audioPlaysAndSeeks() {
        assertTrue("liboplayer.so 没加载成功（externalNativeBuild 关了？）", PlayerNative.load())

        val rec = Recorder()
        PlayerNative.init(rec)
        Thread.sleep(200)

        val wav = File(context.filesDir, "op_test.wav")
        writeWav(wav)

        assertEquals("op_open 应该受理成功（0）", 0, PlayerNative.open(wav.absolutePath, -1, 0, 0))
        assertTrue("10 秒内没收到 EVENT_OPENED，事件数=${rec.eventCount}", rec.opened.await(10, TimeUnit.SECONDS))

        assertTrue("时长应该 > 0，实际 ${rec.durationMs}", rec.durationMs > 0)
        assertTrue("WAV 应该有音轨", rec.hasAudio)
        assertTrue("时长应该约 4 秒，实际 ${rec.durationMs}", rec.durationMs in 3500..4500)

        PlayerNative.play()
        Thread.sleep(1200)
        val pos = PlayerNative.getPosition()
        assertTrue("播放 1.2 秒后位置应该 > 0，实际 $pos", pos > 0)
        assertTrue(
            "状态应该是 PLAYING，实际 ${PlayerNative.getState()}",
            PlayerNative.getState() == PlayerNative.STATE_PLAYING
        )

        assertEquals("seek 应该受理", 0, PlayerNative.seek(500))
        assertTrue("5 秒内没收到 EVENT_SEEK_DONE", rec.seekDone.await(5, TimeUnit.SECONDS))

        assertTrue("不应该有错误事件：${rec.lastError}", rec.lastError.isEmpty())
    }

    /* ------------------------------------------------------------ 视频 */

    @Test
    fun videoRendersToSurface() {
        assertTrue("liboplayer.so 没加载成功", PlayerNative.load())

        val rec = Recorder()
        PlayerNative.init(rec)
        Thread.sleep(200)

        val mp4 = File(context.filesDir, "op_test.mp4")
        writeMp4(mp4)
        assertTrue("合成的 mp4 应该是非空文件", mp4.length() > 1000)

        assertEquals("op_open 应该受理成功（0）", 0, PlayerNative.open(mp4.absolutePath, -1, 0, 0))
        assertTrue("10 秒内没收到 EVENT_OPENED，事件数=${rec.eventCount}", rec.opened.await(10, TimeUnit.SECONDS))

        assertTrue("mp4 应该有视频轨", rec.hasVideo)
        assertTrue("宽高应该 > 0，实际 ${rec.width}x${rec.height}", rec.width > 0 && rec.height > 0)

        // 离屏 Surface：不需要 Activity，也能让 ANativeWindow / EGL 走完整条路径
        val texture = android.graphics.SurfaceTexture(0)
        val surface = android.view.Surface(texture)
        assertTrue(
            "attachSurface 应该成功（EGL 建 surface 失败会返回 false）",
            PlayerNative.attachSurface(surface, 640, 480)
        )

        PlayerNative.play()
        Thread.sleep(1500)
        val pos = PlayerNative.getPosition()
        assertTrue("播放 1.5 秒后位置应该 > 0，实际 $pos", pos > 0)

        // 滤镜只改渲染线程的原子变量并触发重绘，不经过 SDK；这里主要验证不崩
        PlayerNative.setFilter(1)
        Thread.sleep(300)
        PlayerNative.setFilter(0)

        PlayerNative.detachSurface()
        surface.release()
        texture.release()

        assertTrue("不应该有错误事件：${rec.lastError}", rec.lastError.isEmpty())
    }

    /* ------------------------------------------------------------ fd 打开路径 */

    /**
     * 走 fd 而不是路径 —— 这才是真机 App 实际用的方式。
     *
     * MainActivity 从 SAF 拿到的是 ParcelFileDescriptor（content:// 无法直接 fopen），
     * 只能把 fd 交给 SDK，path 只当扩展名提示。这条路径和"路径打开"在 SDK 内部
     * 走的是不同分支，必须单独验证。
     *
     * 另外验证 fd 的所有权：测试里自己关，SDK 不能关（关了会 EBADF）。
     */
    @Test
    fun opensThroughFileDescriptor() {
        assertTrue("liboplayer.so 没加载成功", PlayerNative.load())

        val rec = Recorder()
        PlayerNative.init(rec)
        Thread.sleep(200)

        val wav = File(context.filesDir, "op_test_fd.wav")
        writeWav(wav)

        val pfd = android.os.ParcelFileDescriptor.open(
            wav, android.os.ParcelFileDescriptor.MODE_READ_ONLY
        )
        try {
            // 注意：传文件名（只作扩展名提示），真正读的是 fd
            assertEquals("fd 方式 open 应该受理成功", 0, PlayerNative.open("op_test_fd.wav", pfd.fd, 0, 0))
            assertTrue("10 秒内没收到 EVENT_OPENED", rec.opened.await(10, TimeUnit.SECONDS))
            assertTrue("时长应该 > 0", rec.durationMs > 0)

            PlayerNative.play()
            Thread.sleep(800)
            assertTrue("播放后位置应该推进", PlayerNative.getPosition() > 0)
            PlayerNative.stop()
            assertTrue("不应该有错误事件：${rec.lastError}", rec.lastError.isEmpty())
        } finally {
            pfd.close()
        }
    }

    /* ------------------------------------------------------------ 控制器层 */

    /**
     * 直接驱动 PlayerController —— 这就是 MainActivity 实际用的那一层。
     *
     * 覆盖点：
     *   - controller.init() → isNativeReady = true（load + JNI init 都成功）
     *   - onEvent 在 SDK 线程触发 → controller 用 mainHandler 切主线程 → lambda
     *   - OPENED 后 controller 自动调 play()，进度通过 onDisplay 回来
     *   - 出错时走 onError，而不是抛异常
     *
     * 这一步和前面的 PlayerNative 测试互补：前面验证 C++，这里验证
     * "C++ 回调 → 主线程 → UI 回调" 这条 Kotlin 侧的装配。
     */
    @Test
    fun controllerDrivesPlayback() {
        val controller = com.example.oplayer.player.PlayerController()
        val opened = CountDownLatch(1)
        val displayed = CountDownLatch(1)
        val failed = java.util.concurrent.atomic.AtomicReference<String>("")

        controller.onOpened = { info ->
            if (info.durationMs > 0) opened.countDown()
        }
        controller.onDisplay = { ms ->
            if (ms > 0) displayed.countDown()
        }
        controller.onError = { msg -> failed.set(msg) }

        controller.init()
        assertTrue("controller 应该 ready（native 已加载并 init）", controller.isNativeReady)

        val wav = File(context.filesDir, "op_test_ctrl.wav")
        writeWav(wav)

        // fd = -1 → 走 path 分支
        assertEquals("controller.open 应该返回 0", 0, controller.open(wav.absolutePath, -1))
        assertTrue("5 秒内应该收到 onOpened，错误=${failed.get()}", opened.await(5, TimeUnit.SECONDS))
        assertTrue("3 秒内应该有进度回调", displayed.await(3, TimeUnit.SECONDS))

        controller.stop()
        controller.release()
        assertTrue("不应该有错误：${failed.get()}", failed.get().isEmpty())
    }

    /* ------------------------------------------------------------ 媒体合成 */

    /**
     * 手写一个 4 秒 48kHz 单声道 16bit 的 WAV。
     * 两端各 20ms 淡入淡出，避免起播/结束时"啪"一声。
     */
    private fun writeWav(file: File) {
        val sampleRate = 48000
        val seconds = 4
        val freq = 440.0
        val count = sampleRate * seconds
        val dataBytes = count * 2

        FileOutputStream(file).use { out ->
            fun le16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
            fun le32(v: Int) { le16(v and 0xFFFF); le16((v shr 16) and 0xFFFF) }

            out.write("RIFF".toByteArray()); le32(36 + dataBytes)
            out.write("WAVE".toByteArray())
            out.write("fmt ".toByteArray()); le32(16)
            le16(1)              // PCM
            le16(1)              // 单声道
            le32(sampleRate)
            le32(sampleRate * 2) // byte rate
            le16(2)              // block align
            le16(16)             // bits
            out.write("data".toByteArray()); le32(dataBytes)

            val fade = (sampleRate * 0.02).toInt()
            val buf = ByteArray(dataBytes)
            for (i in 0 until count) {
                var amp = 0.35
                if (i < fade) amp *= i.toDouble() / fade
                else if (i > count - fade) amp *= (count - i).toDouble() / fade
                val v = (sin(2 * PI * freq * i / sampleRate) * amp * 32767).toInt()
                buf[i * 2] = (v and 0xFF).toByte()
                buf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            out.write(buf)
        }
    }

    /**
     * 用 MediaCodec 编 30 帧 320x240 H.264（每帧颜色渐变），再 MediaMuxer 封装成 mp4。
     *
     * 为什么要在测试里合成：仓库里不带二进制样本，而 adb push 的文件 App 读不了
     * （见类注释）。这样测试在任何模拟器/真机上都能跑。
     *
     * 关键点：
     *  - COLOR_FormatYUV420Flexible + getInputImage() 是最省事的填法（不用自己算 NV12 布局）
     *  - 必须处理 INFO_OUTPUT_FORMAT_CHANGED 才能 addTrack / start muxer
     *  - 最后一帧要带 BUFFER_FLAG_END_OF_STREAM，否则 muxer 可能收不到完整的 track
     */
    private fun writeMp4(file: File) {
        val width = 320
        val height = 240
        val fps = 15
        val frames = 30

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            setInteger(MediaFormat.KEY_BIT_RATE, 800_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()

        val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        val info = MediaCodec.BufferInfo()

        try {
            var frame = 0
            var eosQueued = false
            while (true) {
                // ---- 送输入 ----
                if (!eosQueued) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val image = codec.getInputImage(inIndex)
                        if (image != null) {
                            fillYuv(image, frame, frames)
                        }
                        val ptsUs = frame * 1_000_000L / fps
                        if (frame == frames - 1) {
                            codec.queueInputBuffer(
                                inIndex, 0, image?.let { width * height * 3 / 2 } ?: 0,
                                ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            eosQueued = true
                        } else {
                            codec.queueInputBuffer(
                                inIndex, 0, image?.let { width * height * 3 / 2 } ?: 0,
                                ptsUs, 0
                            )
                        }
                        frame++
                    }
                }

                // ---- 取输出 ----
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (eosQueued) break
                    continue
                }
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIndex = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                    continue
                }
                if (outIndex < 0) continue

                val buf = codec.getOutputBuffer(outIndex)
                if (buf != null && info.size > 0 && muxerStarted) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    muxer.writeSampleData(trackIndex, buf, info)
                }
                codec.releaseOutputBuffer(outIndex, false)

                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            if (muxerStarted) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    /** 把 YUV420 的 Image 填成"随时间移动的彩条"，保证每帧都不一样 */
    private fun fillYuv(image: android.media.Image, frame: Int, total: Int) {
        val w = image.width
        val h = image.height
        val shift = (frame * 8) % w

        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        for (row in 0 until h) {
            for (col in 0 until w) {
                val x = (col + shift) % w
                val v = if ((x / 32) % 2 == 0) 220 else 60
                yBuf.put(row * yRowStride + col * yPixStride, v.toByte())
            }
        }

        // U / V 用固定值 → 画面是灰阶彩条，不挑色彩空间
        for (i in 1..2) {
            val p = image.planes[i]
            val b = p.buffer
            val rs = p.rowStride
            val ps = p.pixelStride
            val cw = w / 2
            val ch = h / 2
            for (row in 0 until ch) {
                for (col in 0 until cw) {
                    b.put(row * rs + col * ps, 128.toByte())
                }
            }
        }
    }
}
