package com.example.oplayer

import android.app.AlertDialog
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.oplayer.databinding.ActivityPlayerBinding
import com.example.oplayer.player.MediaInfo
import com.example.oplayer.player.PlayerController
import com.example.oplayer.player.PlayerNative
import java.util.Locale
import kotlin.math.abs

/**
 * 播放器的 UI 壳 —— 这个文件**一行 native 代码都不写**，也**不直接调 PlayerNative**
 * （唯一例外是底部用到 `PlayerNative.STATE_*` 常量做分支）。
 *
 * ## 它和 Native 的关系
 * ```
 * MainActivity ──controller.xxx()──▶ PlayerController ──▶ PlayerNative ──▶ C++ op-SDK
 *        ▲                                   │
 *        └──── lambda 回调（主线程）◀──────────┘
 * ```
 * - 所有"控制"都走 `controller`（open/play/pause/seek/attachSurface/changeSpeed…）
 * - 所有"结果"都从 `setupController()` 里注册的 5 个 lambda 回来：
 *   `onOpened`（拿到时长宽高）/ `onDisplay`（进度）/ `onState`（播放状态）/
 *   `onCompleted`（自动下一集）/ `onError`（弹错误框）
 * - `controller` 内部已把回调切到主线程，所以这些 lambda 里可以直接改控件
 *
 * ## 文件结构（按出现顺序）
 * | 区块 | 干什么 |
 * |---|---|
 * | 字段 / playlist | UI 状态、播放列表、绑定对象 |
 * | gestureListener | 单击显隐控制条、双击左/右快退快进、长按加速 |
 * | pickFilesLauncher | SAF 选文件（可多选） |
 * | surfaceCallback | Surface 的生命周期 → 通知 controller attach/detach |
 * | onCreate / onDestroy | 初始化顺序、退出时的释放顺序（先 stop 再关 fd） |
 * | setupController | 注册 5 个回调，把 controller 的状态映射成 UI 状态 |
 * | setupViews | 找控件 + 事件绑定（按钮、进度条拖动、手势层） |
 * | 表面 | attachSurface / refreshSurface / rebindSurfaceChain（旋转重建） |
 * | 手势与自动隐藏 | 控制条 3 秒自动隐藏、双击 seek、长按倍速 |
 * | 播放控制 | 播放/暂停/停止/倍速/滤镜/全屏/方向/沉浸式 |
 * | 菜单 / 弹窗 | 打开菜单、滤镜菜单、URL 输入、错误框 |
 * | 播放列表 | 抽屉的显示隐藏、增删、上一集/下一集 |
 * | fd 生命周期 | SAF 的 ParcelFileDescriptor 什么时候能关（最容易出错的地方） |
 * | UI 刷新 | refreshUi / updateProgressUi / 各种 enabled 判断 |
 * | 工具 / 适配器 | 文件名、错误码转文案、时间格式化、ListAdapter |
 *
 * ## 结构（自下而上）
 * 视频 Surface → 无画面时的黑底占位 → 手势层 → 顶栏/底栏 → 播放列表抽屉。
 * 播放内核、视频渲染、音频输出都在 Native 层，这里只做 UI 与交互。
 */
class MainActivity : AppCompatActivity() {

    private data class PlayItem(val name: String, val uri: Uri)

    private lateinit var binding: ActivityPlayerBinding
    private val controller = PlayerController()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var playing = false
    private var initialized = false
    private var opening = false
    private var videoVisible = false
    private var isStream = false
    private var durationMs = 0L
    private var displayMs = 0L
    private var speed = 1.0
    private var mediaName = ""

    private val playlist = mutableListOf<PlayItem>()
    private var currentIndex = -1
    private var playlistVisible = false
    private var fullscreen = false
    private var controlsVisible = true

    private var urlText = ""
    private var urlDialogVisible = false
    private var errorDialogVisible = false

    private var surfaceWidth = 0
    private var surfaceHeight = 0

    // 当前片源的 fd 与待关闭队列：open/stop 都是异步投递，
    // demux 线程可能还在读旧 fd，等新片源 OPENED、或收到 STOPPED 后再关。
    private var currentPfd: ParcelFileDescriptor? = null
    private var pendingClosePfd: ParcelFileDescriptor? = null

    private var holding = false
    private var speedBeforeHold = 1.0

    private var hideRunnable: Runnable? = null
    private var hideToken = 0

    private var playFirstOnPick = false

    private val playlistAdapter = PlaylistAdapter()

    private val refreshRunnable = Runnable { refreshSurface() }

    private val gestureListener = object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            handleSingleTap()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            handleDoubleTapAt(e.x)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            startHoldSpeed()
        }
    }

    private val pickFilesLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            val additions = uris.map { PlayItem(displayNameOf(it), it) }
            val startIndex = playlist.size
            playlist.addAll(additions)
            updatePlaylistUi()
            if (playFirstOnPick) playIndex(startIndex)
            playFirstOnPick = false
        }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            attachSurface()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            surfaceWidth = width
            surfaceHeight = height
            if (controller.isNativeReady) {
                controller.resizeSurface(width, height)
                scheduleRefreshSurface()
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            controller.detachSurface()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupController()
        setupViews()
        controller.init()
        refreshUi()
        applyControlsVisibility()
    }

    override fun onDestroy() {
        cancelHide()
        mainHandler.removeCallbacks(refreshRunnable)
        if (fullscreen) {
            applyImmersive(false)
            applyOrientation(false)
        }
        controller.detachSurface()
        // 先停内核（会 join 内部线程），再关 fd；反过来会让 demux 线程读到已关闭的 fd
        controller.release()
        closeCurrentFile()
        closePendingFile()
        super.onDestroy()
    }

    /* ------------------------------------------------------------ 初始化 */

    private fun setupController() {
        controller.onOpened = { info: MediaInfo ->
            closePendingFile()
            opening = false
            initialized = true
            playing = true
            durationMs = info.durationMs
            displayMs = 0
            isStream = info.isStream
            videoVisible = info.hasVideo
            speed = controller.getSpeed()
            refreshUi()
            pokeControls()
        }

        controller.onDisplay = { ms ->
            displayMs = ms
            updateProgressUi()
        }

        controller.onCompleted = {
            playNext()
        }

        controller.onError = { message ->
            closePendingFile()
            opening = false
            playing = false
            videoVisible = false
            refreshUi()
            showError(message)
        }

        // 点击时先本地翻转，SDK 状态事件回来后再校正，避免图标与实际状态长期不一致
        controller.onState = { state ->
            when (state) {
                PlayerNative.STATE_PLAYING -> playing = true

                PlayerNative.STATE_PAUSED,
                PlayerNative.STATE_STOPPED,
                PlayerNative.STATE_ENDED -> {
                    playing = false
                    // stop 是异步的，收到停止事件后才真正可以关闭上一个片源的 fd
                    if (state == PlayerNative.STATE_STOPPED) closePendingFile()
                }
            }
            refreshUi()
        }
    }

    private fun setupViews() {
        binding.openButton.setOnClickListener { showOpenMenu() }
        binding.playPauseButton.setOnClickListener { togglePlay() }
        binding.stopButton.setOnClickListener { stopPlayback() }
        binding.prevButton.setOnClickListener { playPrev() }
        binding.nextButton.setOnClickListener { playNext() }
        binding.slowButton.setOnClickListener { changeSpeed(-0.1) }
        binding.fastButton.setOnClickListener { changeSpeed(0.1) }
        binding.filterButton.setOnClickListener { showFilterMenu() }
        binding.playlistButton.setOnClickListener { togglePlaylist() }
        binding.fullscreenButton.setOnClickListener { toggleFullscreen() }

        binding.playlistAddButton.setOnClickListener { pickFiles(false) }
        binding.playlistCloseButton.setOnClickListener { hidePlaylist() }

        binding.progressBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar) {
                pokeControls()
                controller.onSliderBegin()
            }

            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                displayMs = progress.toLong()
                controller.onSliderMoving(displayMs)
                updateProgressUi()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                displayMs = seekBar.progress.toLong()
                controller.onSliderEnd(displayMs)
                pokeControls()
            }
        })

        binding.videoSurface.holder.addCallback(surfaceCallback)
        setupGestures()

        binding.playlistList.adapter = playlistAdapter
        binding.playlistList.setOnItemClickListener { _, _, position, _ -> playIndex(position) }
        binding.playlistList.setOnItemLongClickListener { _, _, position, _ ->
            showPlaylistItemMenu(position)
            true
        }

        updatePlaylistUi()
    }

    private fun setupGestures() {
        val detector = GestureDetector(this, gestureListener)
        binding.gestureLayer.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (holding) {
                        endHoldSpeed()
                        detector.onTouchEvent(event)
                        return@setOnTouchListener true
                    }
                }
            }
            detector.onTouchEvent(event)
            true
        }
    }

    /**
     * 旋转/进出全屏时回调（Manifest 里声明了 configChanges=orientation|screenSize，
     * 所以 Activity **不会重建**）。
     *
     * 既然不重建，系统就不会帮我们重新 layout，必须自己：
     *   1. 按新窗口尺寸重新 attach 表面（SurfaceView 的 surface 已经被系统重建过）
     *   2. 重绘一帧，避免暂停状态下旋转后一直黑屏
     *   3. 重排控制条（横屏时底栏更宽，别沿用竖屏的边距）
     *
     * 之前没有这个回调，全靠 toggleFullscreen 里 700ms 的定时器硬等，
     * 旋转慢一点就会「转过去了但还是黑屏」，这就是全屏横屏适配没做好的根因。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 交给下一帧：此时 SurfaceView 已经按新方向重新测量过了
        binding.root.post {
            if (isFinishing || isDestroyed) return@post
            attachSurface()
            refreshSurface()
            applyControlsVisibility()
        }
    }

    /* ------------------------------------------------------------ 表面 */

    private fun attachSurface() {
        val holder = binding.videoSurface.holder
        val surface = holder.surface ?: return
        if (!surface.isValid) return
        val frame = holder.surfaceFrame
        surfaceWidth = frame.width()
        surfaceHeight = frame.height()
        controller.attachSurface(surface, surfaceWidth, surfaceHeight)
    }

    private fun refreshSurface() {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        controller.refreshSurface(surfaceWidth, surfaceHeight)
    }

    private fun scheduleRefreshSurface() {
        mainHandler.removeCallbacks(refreshRunnable)
        mainHandler.postDelayed(refreshRunnable, 120)
    }

    /** 旋转 / 进出全屏后重新绑定表面，并按新尺寸主动重绘一帧（暂停时不会再有新帧） */
    private fun rebindSurfaceChain() {
        if (isFinishing || isDestroyed) return
        // 第一次是"主动换向"：先解绑旧 Surface（它绑定在旧方向的窗口上）
        controller.detachSurface()
        attachSurface()
        refreshSurface()
        // 旋转动画期间 SurfaceView 可能还会再重建一次 surface，补两次兜底。
        // 间隔从 500/600ms 缩短到 250/600ms：多数机器 250ms 内就定型了，
        // 提前重绑能明显减少"转完还黑一下"的时间。
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            attachSurface()
            refreshSurface()
            mainHandler.postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed
                attachSurface()
                refreshSurface()
            }, 600)
        }, 250)
    }

    /* ------------------------------------------------------------ 手势与自动隐藏 */

    private fun handleSingleTap() {
        if (controlsVisible) {
            cancelHide()
            controlsVisible = false
            applyControlsVisibility()
        } else {
            pokeControls()
        }
    }

    private fun handleDoubleTapAt(x: Float) {
        if (!fullscreen) {
            // 竖屏保持原行为：双击暂停/播放
            togglePlay()
            pokeControls()
            return
        }
        // 全屏分三块热区：左 1/5 快退、右 1/5 快进、中间 3/5 暂停/播放
        val width = binding.gestureLayer.width.takeIf { it > 0 } ?: 1
        when {
            x < width * 0.2f -> {
                if (canSeekUi()) controller.rewind()
                pokeControls()
            }

            x > width * 0.8f -> {
                if (canSeekUi()) controller.fastForward()
                pokeControls()
            }

            else -> {
                togglePlay()
                pokeControls()
            }
        }
    }

    private fun startHoldSpeed() {
        if (!canSetSpeed() || holding) return
        holding = true
        binding.holdSpeedBadge.visibility = View.VISIBLE
        speedBeforeHold = speed
        setSpeedTo(2.0)
    }

    private fun endHoldSpeed() {
        if (!holding) return
        holding = false
        binding.holdSpeedBadge.visibility = View.GONE
        setSpeedTo(speedBeforeHold)
    }

    private fun setSpeedTo(target: Double) {
        if (abs(target - speed) < 0.05) return
        speed = controller.changeSpeed(target - speed)
        refreshUi()
    }

    private fun pokeControls() {
        controlsVisible = true
        applyControlsVisibility()
        scheduleHide()
    }

    private fun cancelHide() {
        hideToken++
        hideRunnable?.let { mainHandler.removeCallbacks(it) }
        hideRunnable = null
    }

    private fun scheduleHide() {
        cancelHide()
        if (!initialized) return
        val token = hideToken
        val runnable = Runnable {
            if (token != hideToken) return@Runnable
            if (playlistVisible || urlDialogVisible || errorDialogVisible) return@Runnable
            controlsVisible = false
            applyControlsVisibility()
        }
        hideRunnable = runnable
        mainHandler.postDelayed(runnable, CONTROLS_HIDE_DELAY_MS)
    }

    private fun applyControlsVisibility() {
        val visibility = if (controlsVisible) View.VISIBLE else View.GONE
        binding.topBar.visibility = visibility
        binding.controlBar.visibility = visibility
    }

    /* ------------------------------------------------------------ 播放控制 */

    private fun togglePlay() {
        if (!initialized) return
        pokeControls()
        if (playing) {
            controller.pause()
            playing = false
        } else {
            controller.play()
            playing = true
        }
        refreshUi()
    }

    private fun stopPlayback() {
        if (!initialized) return
        controller.stop()
        playing = false
        initialized = false
        videoVisible = false
        isStream = false
        durationMs = 0
        displayMs = 0
        mediaName = ""
        currentIndex = -1
        cancelHide()
        controlsVisible = true
        applyControlsVisibility()
        refreshUi()
        updatePlaylistUi()
        // stop 也是异步的，等 STOPPED 事件回来再关 fd
        deferCloseCurrentFile()
    }

    private fun changeSpeed(delta: Double) {
        if (!initialized || isStream) return
        pokeControls()
        speed = controller.changeSpeed(delta)
        refreshUi()
    }

    private fun applyFilter(type: Int) {
        controller.setFilter(type)
        pokeControls()
    }

    private fun toggleFullscreen() {
        if (!initialized) return
        fullscreen = !fullscreen
        if (fullscreen) hidePlaylist()
        applyOrientation(fullscreen)
        applyImmersive(fullscreen)
        // 旋转完成后再重绑表面（与鸿蒙壳的 700/500/600ms 节拍一致）
        mainHandler.postDelayed({ rebindSurfaceChain() }, 700)
        pokeControls()
    }

    /**
     * 全屏 → 横屏；退出全屏 → 竖屏。
     *
     * 用 SENSOR_LANDSCAPE 而不是 LANDSCAPE：后者锁死一个方向，用户把手机
     * 倒过来看视频时画面不会跟；前者跟随重力，横着拿怎么转都正。
     */
    private fun applyOrientation(landscape: Boolean) {
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun applyImmersive(enable: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !enable)
        val insets = WindowCompat.getInsetsController(window, window.decorView)
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (enable) {
            insets.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            insets.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    /* ------------------------------------------------------------ 菜单 */

    private fun showOpenMenu() {
        val popup = PopupMenu(this, binding.openButton)
        popup.menu.add(0, MENU_OPEN_FILE, 0, getString(R.string.open_file))
        popup.menu.add(0, MENU_OPEN_URL, 1, getString(R.string.open_url))
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_OPEN_FILE -> pickFiles(true)
                MENU_OPEN_URL -> showUrlDialog()
            }
            true
        }
        popup.show()
    }

    private fun showFilterMenu() {
        val popup = PopupMenu(this, binding.filterButton)
        popup.menu.add(0, FILTER_ORIGINAL, 0, getString(R.string.filter_original))
        popup.menu.add(0, FILTER_GRAY, 1, getString(R.string.filter_gray))
        popup.menu.add(0, FILTER_INVERT, 2, getString(R.string.filter_invert))
        popup.menu.add(0, FILTER_WARM, 3, getString(R.string.filter_warm))
        popup.menu.add(0, FILTER_COOL, 4, getString(R.string.filter_cool))
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                FILTER_ORIGINAL -> applyFilter(0)
                FILTER_GRAY -> applyFilter(1)
                FILTER_INVERT -> applyFilter(2)
                FILTER_WARM -> applyFilter(3)
                FILTER_COOL -> applyFilter(4)
            }
            true
        }
        popup.show()
    }

    private fun showPlaylistItemMenu(index: Int) {
        if (index < 0 || index >= playlist.size) return
        AlertDialog.Builder(this)
            .setItems(arrayOf(getString(R.string.menu_play), getString(R.string.menu_delete))) { _, which ->
                if (which == 0) {
                    playIndex(index)
                } else {
                    removeIndex(index)
                }
            }
            .show()
    }

    /* ------------------------------------------------------------ 弹窗 */

    private fun showUrlDialog() {
        val dialog = Dialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_url, null)
        dialog.setContentView(view)

        val input = view.findViewById<EditText>(R.id.urlInput)
        input.setText(urlText)
        view.findViewById<View>(R.id.cancelButton).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.openUrlButton).setOnClickListener {
            urlText = input.text.toString()
            dialog.dismiss()
            openUrl()
        }

        dialog.setOnDismissListener {
            urlDialogVisible = false
            pokeControls()
        }
        configureDialogWindow(dialog, 0.85f)

        urlDialogVisible = true
        dialog.show()
    }

    private fun showError(message: String) {
        errorDialogVisible = true
        val dialog = Dialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_error, null)
        dialog.setContentView(view)
        view.findViewById<TextView>(R.id.errorMessage).text = message
        view.findViewById<View>(R.id.confirmButton).setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            errorDialogVisible = false
            pokeControls()
        }
        configureDialogWindow(dialog, 0.8f)
        dialog.show()
    }

    private fun configureDialogWindow(dialog: Dialog, widthRatio: Float) {
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * widthRatio).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setDimAmount(0.6f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
    }

    /* ------------------------------------------------------------ 播放列表 */

    private fun togglePlaylist() {
        if (playlistVisible) {
            hidePlaylist()
        } else {
            showPlaylist()
        }
    }

    private fun showPlaylist() {
        playlistVisible = true
        binding.playlistOverlay.visibility = View.VISIBLE
        val panelWidth = if (fullscreen) dp(300) else (binding.root.width * 0.72f).toInt()
        binding.playlistPanel.layoutParams =
            binding.playlistPanel.layoutParams.apply { width = panelWidth }
        pokeControls()
    }

    private fun hidePlaylist() {
        playlistVisible = false
        binding.playlistOverlay.visibility = View.GONE
    }

    private fun updatePlaylistUi() {
        playlistAdapter.notifyDataSetChanged()
        val empty = playlist.isEmpty()
        binding.playlistEmptyText.visibility = if (empty) View.VISIBLE else View.GONE
        binding.playlistList.visibility = if (empty) View.GONE else View.VISIBLE
    }

    private fun pickFiles(playFirst: Boolean) {
        playFirstOnPick = playFirst
        try {
            pickFilesLauncher.launch(arrayOf("video/*", "audio/*", "application/octet-stream"))
        } catch (e: ActivityNotFoundException) {
            showError(getString(R.string.error_pick_file, e.message ?: getString(R.string.error_unknown)))
        }
    }

    private fun playIndex(index: Int) {
        if (index < 0 || index >= playlist.size) return
        val item = playlist[index]

        val pfd = try {
            contentResolver.openFileDescriptor(item.uri, "r")
        } catch (e: Exception) {
            showError(getString(R.string.error_read_file, e.message ?: getString(R.string.error_unknown)))
            return
        }
        if (pfd == null) {
            showError(getString(R.string.error_read_file, item.name))
            return
        }

        if (!controller.isNativeReady) {
            runCatching { pfd.close() }
            showError(getString(R.string.native_not_ready))
            return
        }

        opening = true
        // fd 打开时 path 只是扩展名提示，传文件名比传 URI 更干净
        val result = controller.open(item.name, pfd.fd)
        if (result != 0) {
            opening = false
            runCatching { pfd.close() }
            showError(getString(R.string.error_open, openErrorText(result)))
            return
        }

        // open 只是受理，还没真正切换；旧 fd 等新片源 OPENED 后再关
        deferCloseCurrentFile()
        currentPfd = pfd
        currentIndex = index
        mediaName = item.name
        displayMs = 0
        durationMs = 0
        playing = false
        refreshUi()
        updatePlaylistUi()
    }

    private fun openUrl() {
        val url = urlText.trim()
        if (!(url.startsWith("rtmp://") || url.startsWith("http://") || url.startsWith("https://"))) {
            showError(getString(R.string.error_url_scheme))
            return
        }
        if (!controller.isNativeReady) {
            showError(getString(R.string.native_not_ready))
            return
        }

        opening = true
        val result = controller.open(url, -1)
        if (result != 0) {
            opening = false
            showError(getString(R.string.error_open, openErrorText(result)))
            return
        }

        deferCloseCurrentFile()
        currentIndex = -1
        mediaName = url
        displayMs = 0
        durationMs = 0
        playing = false
        refreshUi()
        updatePlaylistUi()
    }

    private fun playNext() {
        if (isStream || playlist.isEmpty()) return
        val count = playlist.size
        val next = if (currentIndex < 0) 0 else (currentIndex + 1) % count
        playIndex(next)
    }

    private fun playPrev() {
        if (isStream || playlist.isEmpty()) return
        val count = playlist.size
        val prev = if (currentIndex < 0) count - 1 else (currentIndex - 1 + count) % count
        playIndex(prev)
    }

    private fun removeIndex(index: Int) {
        if (index < 0 || index >= playlist.size) return
        playlist.removeAt(index)

        if (index < currentIndex) {
            currentIndex -= 1
        } else if (index == currentIndex) {
            // 正在播的文件被移出列表：播放不停，但没有对应行了
            currentIndex = -1
        }
        updatePlaylistUi()
    }

    /* ------------------------------------------------------------ fd 生命周期 */

    private fun closeCurrentFile() {
        closeQuietly(currentPfd)
        currentPfd = null
    }

    /** 把当前 fd 挪到待关闭队列：内核真正停/切完成（OPENED/STOPPED）后再关 */
    private fun deferCloseCurrentFile() {
        closePendingFile()
        pendingClosePfd = currentPfd
        currentPfd = null
    }

    private fun closePendingFile() {
        closeQuietly(pendingClosePfd)
        pendingClosePfd = null
    }

    private fun closeQuietly(pfd: ParcelFileDescriptor?) {
        if (pfd == null) return
        runCatching { pfd.close() }
    }

    /* ------------------------------------------------------------ UI 刷新 */

    private fun refreshUi() {
        binding.placeholderLayer.visibility = if (videoVisible) View.GONE else View.VISIBLE
        binding.placeholderStatus.text = when {
            !initialized && opening -> getString(R.string.placeholder_opening)
            !initialized -> getString(R.string.placeholder_idle)
            else -> getString(R.string.placeholder_audio)
        }

        binding.titleText.text = if (mediaName.isNotEmpty()) {
            getString(R.string.playing_prefix, mediaName)
        } else {
            getString(R.string.not_playing)
        }

        binding.playPauseButton.setImageResource(if (playing) R.drawable.pause_btn else R.drawable.start_btn)
        setControlEnabled(binding.playPauseButton, initialized)
        setControlEnabled(binding.stopButton, initialized)
        setControlEnabled(binding.prevButton, canSwitchTrack())
        setControlEnabled(binding.nextButton, canSwitchTrack())
        setControlEnabled(binding.slowButton, canSetSpeed())
        setControlEnabled(binding.fastButton, canSetSpeed())
        binding.progressBar.isEnabled = canSeekUi()

        binding.speedText.text = getString(R.string.speed_value, speed)
        updateProgressUi()
    }

    private fun updateProgressUi() {
        val max = if (durationMs > 0) {
            durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
        } else {
            1
        }
        if (binding.progressBar.max != max) binding.progressBar.max = max

        val progress = displayMs.coerceIn(0L, max.toLong()).toInt()
        if (binding.progressBar.progress != progress) binding.progressBar.progress = progress

        binding.positionText.text = formatTime(displayMs)
        binding.durationText.text = formatTime(durationMs)
    }

    private fun setControlEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.alpha = if (enabled) 1f else 0.35f
    }

    private fun canSeekUi(): Boolean = initialized && !isStream

    private fun canSetSpeed(): Boolean = initialized && !isStream

    private fun canSwitchTrack(): Boolean = initialized && !isStream && playlist.size > 1

    /* ------------------------------------------------------------ 工具 */

    private fun displayNameOf(uri: Uri): String {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) name = cursor.getString(index)
                }
            }
        } catch (_: Exception) {
            // 拿不到显示名就用 URI 兜底
        }
        return name ?: uri.lastPathSegment ?: uri.toString()
    }

    private fun openErrorText(code: Int): String = when (code) {
        -1 -> "参数无效"
        -2 -> "无法打开文件（不存在、格式不支持或网络失败）"
        -3 -> "文件里没有可播放的音视频流"
        -4 -> "当前平台不支持该编码"
        -5 -> "播放器尚未就绪"
        -6 -> "播放器忙，请稍后再试"
        -7 -> "读写失败"
        -8 -> "播放器内部错误"
        else -> "错误码 $code"
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /* ------------------------------------------------------------ 适配器 */

    private inner class PlaylistAdapter : BaseAdapter() {
        override fun getCount(): Int = playlist.size

        override fun getItem(position: Int): PlayItem = playlist[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_playlist, parent, false)
            view.findViewById<TextView>(R.id.itemIndex).text = (position + 1).toString()
            view.findViewById<TextView>(R.id.itemName).text = playlist[position].name
            view.setBackgroundColor(
                if (position == currentIndex) {
                    ContextCompat.getColor(this@MainActivity, R.color.panel_item_selected)
                } else {
                    Color.TRANSPARENT
                },
            )
            return view
        }
    }

    private companion object {
        const val CONTROLS_HIDE_DELAY_MS = 3000L

        const val MENU_OPEN_FILE = 1
        const val MENU_OPEN_URL = 2

        const val FILTER_ORIGINAL = 11
        const val FILTER_GRAY = 12
        const val FILTER_INVERT = 13
        const val FILTER_WARM = 14
        const val FILTER_COOL = 15
    }
}
