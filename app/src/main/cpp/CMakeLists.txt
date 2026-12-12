# =============================================================================
#  Native 构建骨架（TODO(owner: me) 由项目所有者实现）
#
#  这个文件只做三件事：
#    1) 把预编译的播放内核 libop_sdk.so 声明成"已存在的库"（IMPORTED），
#       让链接器知道去哪儿找它；
#    2) 把我们自己的 JNI 桥编译成 liboplayer.so；
#    3) 给 liboplayer.so 打上必须的链接选项（16KB 页对齐、隐藏符号）。
#
#  一句话记住分工：
#    libop_sdk.so  = 播放内核（别人编好的，我们只链接，不改）
#    liboplayer.so = 我们的壳（JNI 桥 + 以后的渲染/音频），Kotlin 里
#                    System.loadLibrary("oplayer") 加载的就是它
#
#  ⚠ 当前 app/build.gradle.kts 里的 externalNativeBuild 是关闭的：
#    等 player_jni.cpp 的 TODO 写完、把下面两个 TODO 也补完，再去 Gradle 打开。
#    关闭时这个文件根本不会被执行，改它不会影响 APK。
# =============================================================================

# Gradle 里写的是 3.22.1；这里要求同样的最低版本，避免用到未安装的 CMake 特性
cmake_minimum_required(VERSION 3.22.1)

# 项目名 = 产物名：会生成 liboplayer.so（CMake 自动加 lib 前缀和 .so 后缀）
# LANGUAGES C CXX：桥用 C++ 写，但头部是纯 C 接口，两个都声明上更省事
project(oplayer LANGUAGES C CXX)

# JNI 桥用到 C++17（std::atomic、std::string 等）
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# op_player.h 里的 OP_API 宏：
#   - Windows 下需要 __declspec(dllimport/dlllexport)，
#   - Android/Linux 下它展开成 visibility("default") 或空，这个宏其实"无害"，
#     写上是为了和 Windows 端的编译选项保持一致，将来共用一份源码不踩坑。
add_compile_options(-DOP_USE_SHARED)

# ---------------------------------------------------------------------------
# 1) 预编译的播放内核：两个 ABI 都只在 src/main/jniLibs/<abi>/ 一处
#    - 每个目录 9 个 .so（libop_sdk + 7 个 libav* + libc++_shared）
#    - 这里只"引用"它，不复制、不编译：链接和打包共用同一份文件
#    - ${ANDROID_ABI} 由 Gradle 按每个 ABI 分别传进来：arm64-v8a / x86_64
#    - 进不进 APK 不归这里管，由 build.gradle.kts 的 abiFilters 决定
# ---------------------------------------------------------------------------
set(OP_SDK_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}")
set(OP_SDK_LIB "${OP_SDK_DIR}/libop_sdk.so")

# 提前检查：比让编译器吐一堆 "undefined reference to op_version" 好定位得多
if(NOT EXISTS "${OP_SDK_LIB}")
    message(FATAL_ERROR
            "找不到 ${ANDROID_ABI} 版本的 libop_sdk.so：${OP_SDK_LIB}\n"
            "请确认 app/src/main/jniLibs/${ANDROID_ABI}/ 下已放入 op-SDK 的 9 个 .so")
endif()

# IMPORTED = "这个库已经存在，别去编译它"。
# 链接时 CMake 会读它的 SONAME（libop_sdk.so），在 liboplayer.so 里记一条
# DT_NEEDED:libop_sdk.so；运行时系统按名字去 APK 的 lib/<abi>/ 里找，
# 再顺着 libop_sdk.so 自己的 DT_NEEDED 加载 libav*.so 和 libc++_shared.so。
# 所以 9 个 .so 必须在同一个目录 —— 这正是它们都放在 jniLibs/<abi>/ 的原因。
add_library(op_sdk SHARED IMPORTED)
set_target_properties(op_sdk PROPERTIES IMPORTED_LOCATION "${OP_SDK_LIB}")

# ---------------------------------------------------------------------------
# 2) JNI 桥：liboplayer.so
#    Kotlin 侧 System.loadLibrary("oplayer") 加载的就是这个
# ---------------------------------------------------------------------------
add_library(oplayer SHARED
    player_jni.cpp        # JNI 桥：25 个 external 方法 + 三路回调 + 线程附着
    video_renderer.cpp    # 视频：Surface → EGL → GLES3，YUV420P 三纹理 + 5 档滤镜
    audio_sink.cpp        # 音频：op_audio_read（拉）→ AudioTrack（推）
)

# 头文件搜索路径。代码里写 #include "op/op_player.h" 能解析，靠的是第二条：
#   ${CMAKE_CURRENT_SOURCE_DIR}            = app/src/main/cpp 自己
#   ../../../../third_party/op-sdk/include = 项目根/third_party/op-sdk/include
#   （cpp → main → src → app → 项目根，正好四级）
# 注意头文件里有 #include <stdint.h>，且是 UTF-8 带 BOM，别用记事本另存成 GBK。
target_include_directories(oplayer PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/op-sdk/include")

# 链接顺序有讲究：op_sdk 在前，系统库在后。
#   op_sdk : 播放内核（op_create / op_open / op_play ...）
#   android: ANativeWindow_fromSurface 等（attachSurface 要用）
#   log    : __android_log_print（把 SDK 日志转发到 logcat）
target_link_libraries(oplayer
    op_sdk
    android
    log
    # 视频渲染要用的两个系统库：
    #   EGL      —— 建 display/context/surface，把 GL 画到 Surface 上
    #   GLESv3   —— GL_R8 纹理、#version 300 es 着色器（ES2 不支持 GL_R8）
    EGL
    GLESv3
)

# ---------------------------------------------------------------------------
# 3) 两个链接选项（都是有原因的，别删）
# ---------------------------------------------------------------------------
# (a) 16 KB 页对齐。Android 15（targetSdk 35+）起要求 .so 的 LOAD 段按 16KB
#     对齐，否则装到某些机型上直接 dlopen 失败。NDK r28 默认已是 16KB，
#     这里显式写出来，换回 r27 或别人环境时不会悄悄退化。
#     验证：llvm-readelf -lW liboplayer.so | grep LOAD  → Align 0x4000
target_link_options(oplayer PRIVATE "-Wl,-z,max-page-size=16384")

# (b) 隐藏静态库（libc++_static.a 等）里的所有符号。
#     我们用的是静态 libc++，SDK 依赖的是 libc++_shared.so，两份 libc++ 同时存在
#     时，若我们的符号可见，可能把 SDK 内部的 std:: 符号"截胡"过去，出现极难查的
#     诡异崩溃。这条让静态库符号不导出；而 JNIEXPORT 的函数来自本项目源文件，
#     不受影响，照常能被 Java 找到。
target_link_options(oplayer PRIVATE "-Wl,--exclude-libs,ALL")
