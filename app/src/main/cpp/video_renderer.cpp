#include "video_renderer.h"

#include <android/log.h>

#include <algorithm>
#include <cstring>

#define TAG "OPlayerGL"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* =============================================================================
 *  渲染实现。建议按这个顺序读：
 *    1. 两个 shader（决定"YUV → RGB"和滤镜怎么算）
 *    2. pushFrame   —— SDK 线程：把帧拷进来
 *    3. run         —— 渲染线程：等信号、处理窗口变更、调 drawLocked
 *    4. drawLocked  —— 上传纹理 + 画四边形 + swap
 *    5. ensureContext / ensureSurface / initGl —— EGL 与 GL 的初始化顺序
 * ========================================================================== */

namespace {

// ---------------------------------------------------------------------------
// 顶点着色器：把全屏四边形（-1..1）乘一个等比缩放的系数，贴到视口里
//
// uScale 的算法在 drawLocked() 里：视频比视口"更宽"就压 x，否则压 y，
// 效果就是"黑边居中、不拉伸"。用 uniform 而不是改顶点数据，是因为
// 每次尺寸变化只改两个 float，比重新上传 VBO 便宜。
// ---------------------------------------------------------------------------
const char* kVertexShader = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTex;
uniform vec2 uScale;
out vec2 vTex;
void main() {
    vTex = aTex;
    gl_Position = vec4(aPos * uScale, 0.0, 1.0);
}
)";

// ---------------------------------------------------------------------------
// 片元着色器：三张 GL_R8 纹理（Y/U/V 各一张）→ BT.601 转 RGB → 5 档滤镜
//
// 关键点：
//  - 用三张单通道纹理而不是一张 RGB：YUV420P 本来就是三个平面，
//    U/V 只有一半分辨率，用 texture() 采样时靠 GL_LINEAR 自动上采样。
//  - BT.601 limited range：FFmpeg 解出来的 yuv420p 默认是 16~235，
//    所以先 (y-16/255)*1.164383 把范围拉回 0..1，否则画面会发灰。
//  - uv.y 翻转：GL 的纹理坐标原点在左下，而视频帧第一行是"顶部"。
//  - 滤镜用 uniform int 做分支：这是"每像素一次"的分支，但只有 5 档、
//    分支很短，移动 GPU 上代价可忽略；比准备 5 个 program 简单得多。
// ---------------------------------------------------------------------------
const char* kFragmentShader = R"(#version 300 es
precision mediump float;
in vec2 vTex;
out vec4 fragColor;
uniform sampler2D uY;
uniform sampler2D uU;
uniform sampler2D uV;
uniform int uFilter;

vec3 yuvToRgb(float y, float u, float v) {
    float yy = (y - 16.0 / 255.0) * 1.164383;
    float uu = u - 128.0 / 255.0;
    float vv = v - 128.0 / 255.0;
    float r = yy + 1.596027 * vv;
    float g = yy - 0.391762 * uu - 0.812968 * vv;
    float b = yy + 2.017232 * uu;
    return clamp(vec3(r, g, b), 0.0, 1.0);
}

void main() {
    // 直接用顶点着色器传来的纹理坐标，**不要再翻转 y**：
    // 四边形顶点的 texcoord 已经是"屏幕上方 → v=0"，而 GL 的 v=0 正好是
    // 上传数据的第一行（视频的顶行）。早先这里写了 uv.y = 1 - vTex.y，
    // 结果整幅画面上下颠倒（实测 output30fps.mp4 能复现）。
    vec2 uv = vTex;
    float y = texture(uY, uv).r;
    float u = texture(uU, uv).r;
    float v = texture(uV, uv).r;
    vec3 rgb = yuvToRgb(y, u, v);

    if (uFilter == 1) {
        // 灰度：按人眼亮度权重
        float g = dot(rgb, vec3(0.299, 0.587, 0.114));
        rgb = vec3(g);
    } else if (uFilter == 2) {
        rgb = 1.0 - rgb;                       // 反色
    } else if (uFilter == 3) {
        // 暖色：抬红、压蓝
        rgb = vec3(min(rgb.r * 1.12 + 0.05, 1.0), rgb.g * 1.02, rgb.b * 0.88);
    } else if (uFilter == 4) {
        // 冷色：抬蓝、压红
        rgb = vec3(rgb.r * 0.88, rgb.g * 1.0, min(rgb.b * 1.15 + 0.04, 1.0));
    }
    fragColor = vec4(rgb, 1.0);
}
)";

/** 编译一个 shader，失败返回 0 并把 info log 打到 logcat */
GLuint compile(GLenum type, const char* src) {
    GLuint shader = glCreateShader(type);
    if (!shader) {
        // 返回 0 且 info log 为空，八成是"没有当前 EGLContext"
        LOGE("glCreateShader failed (no current context?)");
        return 0;
    }
    glShaderSource(shader, 1, &src, nullptr);
    glCompileShader(shader);
    GLint ok = 0;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512] = {0};
        glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
        LOGE("shader compile failed: %s", log);
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

} // namespace

VideoRenderer::VideoRenderer() = default;

VideoRenderer::~VideoRenderer() {
    stop();
}

void VideoRenderer::start() {
    if (thread_.joinable()) return;
    exit_ = false;
    thread_ = std::thread([this] { run(); });
}

void VideoRenderer::stop() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (exit_) return;
        exit_ = true;
    }
    cv_.notify_all();
    if (thread_.joinable()) thread_.join();

    // 线程已经退出，现在不会再有人碰 EGL，可以安全释放窗口引用
    std::lock_guard<std::mutex> lock(mutex_);
    if (pendingWindow_) {
        ANativeWindow_release(pendingWindow_);
        pendingWindow_ = nullptr;
    }
    if (window_) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }
}

void VideoRenderer::attach(ANativeWindow* win, int width, int height) {
    // 先 acquire：调用方（JNI 层）会在返回后 release 掉自己那份，
    // 我们这里必须自己持有一份，否则窗口可能在渲染线程用之前就被销毁。
    if (win) ANativeWindow_acquire(win);
    LOGI("attach %dx%d win=%p", width, height, static_cast<void*>(win));
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (pendingWindow_) ANativeWindow_release(pendingWindow_);
        pendingWindow_ = win;
        windowChanged_ = true;
        surfaceW_ = width;
        surfaceH_ = height;
        dirty_ = true;
    }
    cv_.notify_all();
}

void VideoRenderer::detach() {
    LOGI("detach");
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (pendingWindow_) {
            ANativeWindow_release(pendingWindow_);
            pendingWindow_ = nullptr;
        }
        // 把 pending 置空 + windowChanged_ = true，渲染线程就会销毁 EGLSurface
        windowChanged_ = true;
        dirty_ = true;
    }
    cv_.notify_all();
}

void VideoRenderer::resize(int width, int height) {
    if (width <= 0 || height <= 0) return;
    std::lock_guard<std::mutex> lock(mutex_);
    surfaceW_ = width;
    surfaceH_ = height;
    dirty_ = true;
}

void VideoRenderer::refresh() {
    std::lock_guard<std::mutex> lock(mutex_);
    dirty_ = true;
}

void VideoRenderer::setFilter(int type) {
    if (type < 0 || type > 4) type = 0;
    filter_.store(type);
    // 滤镜变了但可能没有新帧（暂停中），要主动重画一次才看得到效果
    std::lock_guard<std::mutex> lock(mutex_);
    dirty_ = true;
}

void VideoRenderer::pushFrame(const op_frame* frame) {
    if (!frame || !frame->data || frame->width <= 0 || frame->height <= 0) return;

    const int w = frame->width;
    const int h = frame->height;
    const int cw = w / 2;    // YUV420P：U/V 的宽高都是 Y 的一半
    const int ch = h / 2;

    static bool firstFrame = true;
    if (firstFrame) {
        firstFrame = false;
        LOGI("first frame %dx%d fmt=%d size=%d", w, h, frame->format, frame->size);
    }

    std::lock_guard<std::mutex> lock(mutex_);

    // 分辨率变了要重开缓冲，并强制下一帧重建纹理
    if (frameW_ != w || frameH_ != h) {
        frameW_ = w;
        frameH_ = h;
        y_.resize(static_cast<size_t>(w) * h);
        u_.resize(static_cast<size_t>(cw) * ch);
        v_.resize(static_cast<size_t>(cw) * ch);
        texW_ = 0;
        texH_ = 0;
    }

    // op_frame 是"紧凑连续"布局（见 op_player.h 的注释）：
    //   Y = data
    //   U = data     + linesize[0] * height
    //   V = U        + linesize[1] * (height / 2)
    // 行与行之间没有对齐填充，所以这里可以逐行 memcpy（用 stride 兼容万一有填充）。
    const int yStride = frame->linesize[0] > 0 ? frame->linesize[0] : w;
    const int uStride = frame->linesize[1] > 0 ? frame->linesize[1] : cw;
    const int vStride = frame->linesize[2] > 0 ? frame->linesize[2] : cw;
    const uint8_t* ySrc = frame->data;
    const uint8_t* uSrc = ySrc + static_cast<size_t>(yStride) * h;
    const uint8_t* vSrc = uSrc + static_cast<size_t>(uStride) * ch;

    for (int r = 0; r < h; ++r) {
        std::memcpy(y_.data() + static_cast<size_t>(r) * w,
                    ySrc + static_cast<size_t>(r) * yStride, w);
    }
    for (int r = 0; r < ch; ++r) {
        std::memcpy(u_.data() + static_cast<size_t>(r) * cw,
                    uSrc + static_cast<size_t>(r) * uStride, cw);
        std::memcpy(v_.data() + static_cast<size_t>(r) * cw,
                    vSrc + static_cast<size_t>(r) * vStride, cw);
    }

    hasFrame_ = true;
    dirty_ = true;
    cv_.notify_all();
}

bool VideoRenderer::ensureContext() {
    if (display_ != EGL_NO_DISPLAY && context_ != EGL_NO_CONTEXT) return true;

    display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display_ == EGL_NO_DISPLAY) {
        LOGE("eglGetDisplay failed");
        return false;
    }
    EGLint major = 0, minor = 0;
    if (!eglInitialize(display_, &major, &minor)) {
        LOGE("eglInitialize failed: 0x%x", eglGetError());
        display_ = EGL_NO_DISPLAY;
        return false;
    }

    // 要 ES3（shader 里用了 #version 300 es / GL_R8 / layout(location)），
    // 所以 RENDERABLE_TYPE 必须是 EGL_OPENGL_ES3_BIT。
    const EGLint configAttrs[] = {
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_NONE
    };
    EGLint numConfigs = 0;
    if (!eglChooseConfig(display_, configAttrs, &config_, 1, &numConfigs) || numConfigs < 1) {
        LOGE("eglChooseConfig failed: 0x%x", eglGetError());
        return false;
    }

    const EGLint contextAttrs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT, contextAttrs);
    if (context_ == EGL_NO_CONTEXT) {
        LOGE("eglCreateContext failed: 0x%x", eglGetError());
        return false;
    }

    LOGI("EGL context ready (ES %d.%d)", major, minor);
    return true;
}

void VideoRenderer::initGl() {
    if (glReady_) return;

    // 注意：这一段必须在 eglMakeCurrent 之后调用。
    // 没有当前上下文时 glCreateShader 返回 0，而且 glGetShaderInfoLog 是空的，
    // 排查起来非常费劲 —— 这是新手最常踩的一个坑。
    GLuint vs = compile(GL_VERTEX_SHADER, kVertexShader);
    GLuint fs = compile(GL_FRAGMENT_SHADER, kFragmentShader);
    if (!vs || !fs) return;

    program_ = glCreateProgram();
    glAttachShader(program_, vs);
    glAttachShader(program_, fs);
    glLinkProgram(program_);
    GLint linked = 0;
    glGetProgramiv(program_, GL_LINK_STATUS, &linked);
    // shader 对象链接进 program 之后就可以删了，program 自己持有一份
    glDeleteShader(vs);
    glDeleteShader(fs);
    if (!linked) {
        char log[512] = {0};
        glGetProgramInfoLog(program_, sizeof(log), nullptr, log);
        LOGE("program link failed: %s", log);
        return;
    }

    // uniform 位置查一次存起来（每帧再查也行，但没必要）
    uScale_ = glGetUniformLocation(program_, "uScale");
    uFilter_ = glGetUniformLocation(program_, "uFilter");
    uY_ = glGetUniformLocation(program_, "uY");
    uU_ = glGetUniformLocation(program_, "uU");
    uV_ = glGetUniformLocation(program_, "uV");

    // 三张单通道纹理，对应 Y/U/V 三个平面
    glGenTextures(1, &texY_);
    glGenTextures(1, &texU_);
    glGenTextures(1, &texV_);
    for (GLuint t : {texY_, texU_, texV_}) {
        glBindTexture(GL_TEXTURE_2D, t);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        // 边缘 clamp：不然缩放时最外一圈会采样到"另一边"的颜色
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    glBindTexture(GL_TEXTURE_2D, 0);

    // 全屏四边形（TRIANGLE_STRIP 的 4 个顶点）：位置(x,y) + 纹理坐标(u,v)
    const GLfloat verts[] = {
        -1.f, -1.f, 0.f, 1.f,
         1.f, -1.f, 1.f, 1.f,
        -1.f,  1.f, 0.f, 0.f,
         1.f,  1.f, 1.f, 0.f,
    };
    glGenBuffers(1, &vbo_);
    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(verts), verts, GL_STATIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, 0);

    glReady_ = true;
    LOGI("GL resources ready");
}

bool VideoRenderer::ensureSurface() {
    if (!window_) return false;
    // 已经有 surface 且建立在同一个窗口上，直接复用
    if (surface_ != EGL_NO_SURFACE && surfaceWindow_ == window_) return true;

    if (surface_ != EGL_NO_SURFACE) {
        // 先解绑再销毁：销毁一个"当前"的 EGLSurface 在某些驱动上会出问题
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(display_, surface_);
        surface_ = EGL_NO_SURFACE;
    }
    if (!config_) return false;

    // 把 ANativeWindow 包成 EGLSurface：之后所有 GL 绘制都进这个窗口的 BufferQueue
    surface_ = eglCreateWindowSurface(display_, config_, window_, nullptr);
    if (surface_ == EGL_NO_SURFACE) {
        LOGE("eglCreateWindowSurface failed: 0x%x", eglGetError());
        return false;
    }
    surfaceWindow_ = window_;
    if (!eglMakeCurrent(display_, surface_, surface_, context_)) {
        LOGE("eglMakeCurrent failed: 0x%x", eglGetError());
        return false;
    }

    EGLint w = 0, h = 0;
    eglQuerySurface(display_, surface_, EGL_WIDTH, &w);
    eglQuerySurface(display_, surface_, EGL_HEIGHT, &h);
    LOGI("window surface %dx%d", w, h);
    return true;
}

void VideoRenderer::drawLocked() {
    if (!ensureContext()) return;
    if (!ensureSurface()) return;
    // 换过 surface 之后当前上下文会丢，这里再 makeCurrent 一次（幂等）
    if (!eglMakeCurrent(display_, surface_, surface_, context_)) return;

    // GL 资源必须等上下文真正生效后才能建，所以放在这里懒初始化
    if (!glReady_) initGl();
    if (!glReady_) return;

    // 视口尺寸：优先用 UI 传进来的，没有就查 EGLSurface 的真实尺寸
    int vw = surfaceW_;
    int vh = surfaceH_;
    if (vw <= 0 || vh <= 0) {
        EGLint w = 0, h = 0;
        eglQuerySurface(display_, surface_, EGL_WIDTH, &w);
        eglQuerySurface(display_, surface_, EGL_HEIGHT, &h);
        vw = w;
        vh = h;
    }
    if (vw <= 0 || vh <= 0) return;

    static bool firstDraw = true;
    if (firstDraw) {
        firstDraw = false;
        LOGI("first draw %dx%d hasFrame=%d", vw, vh, hasFrame_ ? 1 : 0);
    }

    glViewport(0, 0, vw, vh);
    glClearColor(0.f, 0.f, 0.f, 1.f);
    glClear(GL_COLOR_BUFFER_BIT);

    if (hasFrame_ && frameW_ > 0 && frameH_ > 0) {
        // 等比缩放：只有一边需要压缩，另一边保持满屏（超出的部分由黑边补）
        float sx = 1.f, sy = 1.f;
        const float videoAspect = static_cast<float>(frameW_) / frameH_;
        const float surfaceAspect = static_cast<float>(vw) / vh;
        if (surfaceAspect > videoAspect) {
            sx = videoAspect / surfaceAspect;   // 视口更宽 → 压 x
        } else {
            sy = surfaceAspect / videoAspect;   // 视口更高 → 压 y
        }

        glUseProgram(program_);
        glUniform2f(uScale_, sx, sy);
        glUniform1i(uFilter_, filter_.load());
        // 纹理单元绑定：0/1/2 对应 sampler 里的 uY/uU/uV
        glUniform1i(uY_, 0);
        glUniform1i(uU_, 1);
        glUniform1i(uV_, 2);

        // 单通道紧凑数据没有 4 字节对齐，必须设成 1，否则图像会错位/花屏
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        const int cw = frameW_ / 2;
        const int ch = frameH_ / 2;
        const bool realloc = (texW_ != frameW_ || texH_ != frameH_);

        // 第一帧或分辨率变了：glTexImage2D 分配显存；
        // 其余情况用 glTexSubImage2D 只更新内容（快得多）
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, texY_);
        if (realloc) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, frameW_, frameH_, 0,
                         GL_RED, GL_UNSIGNED_BYTE, y_.data());
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, frameW_, frameH_,
                            GL_RED, GL_UNSIGNED_BYTE, y_.data());
        }
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, texU_);
        if (realloc) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, cw, ch, 0,
                         GL_RED, GL_UNSIGNED_BYTE, u_.data());
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, cw, ch,
                            GL_RED, GL_UNSIGNED_BYTE, u_.data());
        }
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_2D, texV_);
        if (realloc) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, cw, ch, 0,
                         GL_RED, GL_UNSIGNED_BYTE, v_.data());
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, cw, ch,
                            GL_RED, GL_UNSIGNED_BYTE, v_.data());
        }
        texW_ = frameW_;
        texH_ = frameH_;

        // 画四边形。stride = 4 floats（位置 2 + 纹理坐标 2）
        glBindBuffer(GL_ARRAY_BUFFER, vbo_);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat), nullptr);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat),
                              reinterpret_cast<void*>(2 * sizeof(GLfloat)));
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        glDisableVertexAttribArray(0);
        glDisableVertexAttribArray(1);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    // 把这块 buffer 交给 SurfaceFlinger 显示（等 vsync，可能阻塞 ~16ms）
    eglSwapBuffers(display_, surface_);
}

void VideoRenderer::releaseGl() {
    if (display_ == EGL_NO_DISPLAY) return;
    if (surface_ != EGL_NO_SURFACE) {
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(display_, surface_);
        surface_ = EGL_NO_SURFACE;
        surfaceWindow_ = nullptr;
    }
    if (context_ != EGL_NO_CONTEXT) {
        eglDestroyContext(display_, context_);
        context_ = EGL_NO_CONTEXT;
    }
    eglTerminate(display_);
    display_ = EGL_NO_DISPLAY;
    // GL 对象随 context 一起销毁，这里只把句柄清零，避免下次误用
    program_ = 0;
    texY_ = texU_ = texV_ = 0;
    vbo_ = 0;
    texW_ = texH_ = 0;
    glReady_ = false;
}

void VideoRenderer::run() {
    for (;;) {
        ANativeWindow* win = nullptr;
        bool needDraw = false;

        {
            std::unique_lock<std::mutex> lock(mutex_);
            // 没信号就睡着，不占 CPU
            cv_.wait(lock, [this] { return exit_ || windowChanged_ || dirty_; });
            if (exit_) break;

            if (windowChanged_) {
                // 接手新窗口（可能是 nullptr = detach）
                if (window_) ANativeWindow_release(window_);
                window_ = pendingWindow_;
                pendingWindow_ = nullptr;
                windowChanged_ = false;

                // 窗口换了，旧的 EGLSurface 必须销毁（它绑定在旧窗口上）
                if (display_ != EGL_NO_DISPLAY && surface_ != EGL_NO_SURFACE) {
                    eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                    eglDestroySurface(display_, surface_);
                    surface_ = EGL_NO_SURFACE;
                    surfaceWindow_ = nullptr;
                }
            }
            win = window_;
            needDraw = dirty_;
            dirty_ = false;
        }

        if (win && needDraw) {
            drawLocked();
        }
    }

    // 线程退出前把 EGL 资源收拾干净（必须在本线程，因为上下文是线程私有的）
    releaseGl();
}
