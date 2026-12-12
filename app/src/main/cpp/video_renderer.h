#ifndef OP_VIDEO_RENDERER_H
#define OP_VIDEO_RENDERER_H

#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/native_window.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <thread>
#include <vector>

#include "op/op_player.h"

/* =============================================================================
 *  VideoRenderer —— Surface → EGL → GLES3 的视频渲染器
 *
 *  ## 为什么单独开一个线程，而不是在 op_video_cb 里直接画
 *
 *  1. 回调线程放帧，绘制线程画帧：解耦"解码出帧的节奏"和"显示器刷新的节奏"，
 *     也让 SDK 的回调线程尽快返回（回调里阻塞会拖死解码）。
 *  2. 暂停后不再有新帧，但旋转/进出全屏仍要**重绘最后一帧** —— 这份"最后一帧"
 *     必须由我们自己保存，SDK 里的 op_frame 回调返回就失效了。
 *  3. attachSurface / detachSurface 来自 UI 线程，Surface 随时可能被销毁，
 *     EGLSurface 必须跟着重建；这些都必须发生在同一个线程里（EGL 上下文是线程私有的）。
 *
 *  ## 线程模型（很重要）
 *
 *    UI 线程            SDK 回调线程             渲染线程
 *    ─────────         ─────────────           ─────────
 *    attach()   ──┐                            ┌── run(): wait
 *    detach()   ──┤──► mutex_ + cv_ ──────────►│   ensureContext/Surface
 *    resize()   ──┤     (共享状态)              │   drawLocked()
 *    refresh()  ──┤                            │   eglSwapBuffers
 *    setFilter()──┘     pushFrame() ──────────►┘
 *
 *  规则：
 *    - 共享状态一律 mutex_ 保护；改完 notify cv_ 叫醒渲染线程
 *    - EGL/GL 对象**只允许渲染线程**碰（display_/context_/surface_/program_/纹理）
 *    - ANativeWindow 的引用计数：attach() 里 acquire，换窗口/停止时 release
 *
 *  ## 一帧的生命周期
 *
 *    op_video_cb(frame)  ──pushFrame──►  逐行 memcpy 进 y_/u_/v_（因为 frame 只在
 *                                        回调期间有效，**绝不能存指针**）
 *                                     ──► dirty_ = true, notify
 *                                     渲染线程：上传三张 GL_R8 纹理 → 片元着色器
 *                                       做 YUV→RGB → 画到窗口 → eglSwapBuffers
 * ========================================================================== */

class VideoRenderer {
public:
    VideoRenderer();
    ~VideoRenderer();

    /** 起渲染线程。init 时调一次；重复调用无副作用 */
    void start();

    /** 停线程并释放 EGL 资源。destroy 时调；会 join，返回后保证没有渲染线程 */
    void stop();

    /**
     * 绑定/更换 Surface（UI 线程调）。
     *
     * @param win    ANativeWindow_fromSurface 的返回值；本类会 acquire 一份引用，
     *               调用方用完可以立刻 release
     * @param width  视口宽（像素）
     * @param height 视口高（像素）
     */
    void attach(ANativeWindow* win, int width, int height);

    /** 解绑（Surface 被销毁时调）。只销毁 EGLSurface，不退出渲染线程 */
    void detach();

    /** 视口尺寸变化：只改 glViewport，不重建 EGL（重建会闪黑） */
    void resize(int width, int height);

    /** 请求重绘最后一帧（暂停中旋转/全屏后用） */
    void refresh();

    /** 0 原色 / 1 灰度 / 2 反色 / 3 暖色 / 4 冷色 —— 只影响片元着色器 */
    void setFilter(int type);

    /**
     * op_video_cb 里调用：把这一帧的 YUV 拷进内部缓冲。
     *
     * ⚠ 不要存 frame 指针！那只是"回调期间的视图"，返回后内存随时被复用。
     *   所以这里必须同步 memcpy 走。
     */
    void pushFrame(const op_frame* frame);

private:
    /** 渲染线程主循环：等信号 → 处理窗口变更 → 画 */
    void run();

    /** 释放 EGLDisplay/Context/Surface 和 GL 资源（只在渲染线程调） */
    void releaseGl();

    /** 建 EGLDisplay + Config + Context（幂等） */
    bool ensureContext();

    /** 为当前 window_ 建 EGLSurface 并 makeCurrent（幂等） */
    bool ensureSurface();

    /** 编译 shader、建纹理/VBO。必须在 makeCurrent 之后才行（否则 GL 调用静默失败） */
    void initGl();

    /** 真正画一帧。调用前必须已 makeCurrent */
    void drawLocked();

    // ---- 线程与共享状态（mutex_ 保护） ----
    std::thread thread_;
    std::mutex mutex_;
    std::condition_variable cv_;
    bool exit_ = false;      // true = 让渲染线程退出
    bool dirty_ = true;      // true = 有新帧/新尺寸/新滤镜，需要重画

    // ---- Surface / 视口 ----
    ANativeWindow* window_ = nullptr;           // 渲染线程持有的当前窗口（一份引用）
    ANativeWindow* pendingWindow_ = nullptr;    // UI 线程交过来、还没被渲染线程接手的窗口
    bool windowChanged_ = false;                // 有窗口变更待处理
    int surfaceW_ = 0;
    int surfaceH_ = 0;

    // ---- 最新一帧（紧凑 YUV420P，三块分开存） ----
    bool hasFrame_ = false;
    int frameW_ = 0;
    int frameH_ = 0;
    std::vector<uint8_t> y_, u_, v_;

    // ---- 滤镜（原子，UI 线程写、渲染线程读） ----
    std::atomic<int> filter_{0};

    // ---- EGL / GL：只允许渲染线程访问 ----
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface surface_ = EGL_NO_SURFACE;
    ANativeWindow* surfaceWindow_ = nullptr;   // surface_ 建立在哪个窗口上

    GLuint program_ = 0;
    GLuint texY_ = 0, texU_ = 0, texV_ = 0;
    GLuint vbo_ = 0;
    bool glReady_ = false;
    GLint uScale_ = -1;
    GLint uFilter_ = -1;
    GLint uY_ = -1, uU_ = -1, uV_ = -1;
    int texW_ = 0, texH_ = 0;                 // 当前纹理尺寸（变了要 glTexImage2D 重建）
};

#endif // OP_VIDEO_RENDERER_H
