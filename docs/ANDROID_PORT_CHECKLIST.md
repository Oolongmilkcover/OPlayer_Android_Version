# OPlayer Android 壳移植清单

对应工程：鸿蒙壳 `D:\HongmengProject\OPlayer` → Android 壳 `d:\OPlayer`

壳层（UI + 交互 + 状态机）已经搬完，**Native 四块刻意留空**：CMakeLists、JNI 桥接层、视频渲染管线、音频拉流与 AudioTrack。
下面按"已完成 / 待实现 / 验收"三部分列出。

---

## 一、已完成（壳层）

### 工程配置
- [x] `AndroidManifest.xml`：`INTERNET` 权限、`usesCleartextTraffic`、`configChanges`（旋转/全屏不重建 Activity）、`singleTop`
- [x] 主题：无 ActionBar、全屏黑底、状态栏/导航栏跟随黑色
- [x] 颜色 / 字符串 / 圆角 drawable 按鸿蒙壳常量一一对应
- [x] 图标资源从鸿蒙工程 `entry/src/main/resources/base/media` 拷贝到 `res/drawable-nodpi`
- [x] 示例模板清理：`MainActivity` 的 Hello World、`native-lib.cpp`、模板 `CMakeLists.txt`
- [x] `app/build.gradle.kts` 中 `externalNativeBuild` 暂时注释（本机未装 NDK）

### UI（对照 `Index.ets`）
- [x] 视频层：`SurfaceView`（Native 渲染目标）
- [x] 无画面占位层：92dp logo（20dp 圆角）+ OPlayer + 状态文案（选择文件 / 正在打开 / 纯音频）
- [x] 顶栏：圆形 logo、OPlayer、播放标题（"正在播放:xxx" / "暂未播放"）、"打开"胶囊按钮 + 菜单（打开文件 / 打开链接）
- [x] 控制栏：进度条 + 左右时间；左侧六键（播放/暂停、停止、上一集、下一集、减速、加速）+ 倍速文本；右侧三键（滤镜、播放列表、全屏）
- [x] 播放列表抽屉：右侧面板（竖屏 72% / 全屏 300dp）、标题、添加、关闭、空列表提示、行序号 + 文件名、当前行高亮
- [x] 打开链接弹窗、错误弹窗、长按倍速提示（2.0x 倍速）
- [x] 无障碍描述（contentDescription）

### 交互
- [x] 单击显隐控制栏，3 秒自动隐藏（列表/弹窗打开期间不隐藏）
- [x] 双击：竖屏播放/暂停；全屏左 1/5 快退、右 1/5 快进、中间暂停/播放
- [x] 长按：临时 2.0x，松开还原；全屏时沉浸式 + 强制横屏，退出恢复
- [x] 全屏/旋转后按 700/500/600ms 节拍重新绑定 Surface 并重绘最后一帧
- [x] 文件选择：SAF 多选，`ParcelFileDescriptor` 把 fd 交给 Native，路径只作扩展名提示
- [x] fd 生命周期：`open/stop` 异步投递，旧 fd 等新片源 OPENED 或 STOPPED 后再关
- [x] 播放列表：多选追加、点击播放、长按"播放/删除"、播放完成自动下一集
- [x] 网络流：`rtmp:// http:// https://` 校验与打开
- [x] seek 状态机完整移植（前沿立即生效、尾部 120ms 去抖、串行化、进度条钉住目标、落点校正、播放状态恢复）

### 关键文件（Android）
| 文件 | 作用 |
| --- | --- |
| `app/src/main/java/com/example/oplayer/MainActivity.kt` | 壳逻辑：UI、手势、播放列表、全屏、文件选择 |
| `app/src/main/java/com/example/oplayer/player/PlayerController.kt` | 事件分发 + seek 状态机（鸿蒙 `PlayerController.ets` 的 Kotlin 版） |
| `app/src/main/java/com/example/oplayer/player/PlayerNative.kt` | **JNI 契约**（22 个 `external` 方法 + 事件常量 + Listener） |
| `app/src/main/res/layout/activity_player.xml` | 主界面布局 |
| `app/src/main/res/layout/dialog_url.xml` / `dialog_error.xml` | 弹窗 |
| `app/src/main/res/layout/item_playlist.xml` | 播放列表行 |

### SDK 已就位（arm64 真机 + x86_64 模拟器）
- [x] 头文件：`third_party/op-sdk/include/op/op_player.h`
- [x] **arm64-v8a**：`app/src/main/jniLibs/arm64-v8a/`（8 个 `.so`，进正式包）
  `libop_sdk.so` + `libavcodec / libavdevice / libavfilter / libavformat / libavutil / libswresample / libswscale`
- [x] **x86_64**：`app/src/debug/jniLibs/x86_64/`（同样 8 个 `.so`，**只在 debug 变体**）
- 已验证（`llvm-readobj`）：所有库机器字分别为 AArch64 / X86_64，`DT_NEEDED` 闭包完整

来源与构建方式：
- arm64：`D:\QtProject\op-SDK\releaseZip\op-sdk-1.0.0-android-arm64.zip`
  （zip 漏了 `libswresample.so` / `libswscale.so`，已从 `op-sdk-deps\ffmpeg-android-arm64\lib` 补齐）
- x86_64：仓库里原本没有，已用源码现场编出来
  - FFmpeg 8.1（`ffmpeg-8.1-x86_64`，无 nasm 所以 `--disable-x86asm`）
    install 到 `D:\QtProject\op-sdk-deps\ffmpeg-android-x86_64`
  - op-SDK（`build-android-x86_64`，NDK r27c + MinGW Makefiles）
    install 到 `D:\QtProject\op-sdk-deps\op-sdk-android-x86_64`

打包隔离（`app/build.gradle.kts`）：
- `defaultConfig`：`abiFilters = arm64-v8a`
- `debug`：`arm64-v8a + x86_64`
- `release`：`arm64-v8a`
- 实测：`app-debug.apk` 含 16 个 `.so`（arm64 + x86_64），`app-release-unsigned.apk` 只有 8 个（arm64）
- x86_64 库物理上只存在于 `src/debug/jniLibs`，release 变体根本看不到，属于结构性保证

⚠️ `libc++_shared.so` **故意没复制**到 jniLibs：启用 native 构建后 NDK 会自动按 ABI 打包，
手动再放一份会报 `More than one file was found with OS independent path 'lib/<abi>/libc++_shared.so'`。

---

## 二、待你实现（四个学习模块）

### 1. NDK 与 CMakeLists.txt

- [ ] **NDK**：本机已随构建自动装了 `D:\AndroidSDK\ndk\28.2.13676358`，可直接用
- [ ] **CMake 3.22.1**：尚未安装（首次启用 native 构建时 SDK Manager 会自动装）
- [ ] 新建 `app/src/main/cpp/CMakeLists.txt`
- [ ] 恢复 `app/build.gradle.kts` 里的 `externalNativeBuild { cmake { path = ... } }`
- [ ] ABI 已在 Gradle 配好：debug 含 `x86_64`（模拟器）、release 只有 `arm64-v8a`
  - 启用 `externalNativeBuild` 后 AGP 会按同一组 `abiFilters` 自动编两份 `liboplayer.so`
- [ ] 库名必须是 **`oplayer`**（`PlayerNative.load()` 里是 `System.loadLibrary("oplayer")`）
- [ ] 源文件建议：`player_jni.cpp`、`player_core.cpp/.h`、`video_renderer.cpp/.h`、`audio_sink.cpp/.h`
- [ ] include 已就位：`third_party/op-sdk/include`（`#include <op/op_player.h>`）
- [ ] 链接系统库：`log`、`android`、`EGL`、`GLESv3`
- [ ] 链接播放内核：`${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libop_sdk.so`
  （jniLibs 已就位，AGP 会自动把这 8 个 `.so` 打进 APK，无需再手动拷贝）
- [ ] CMake 里 `add_compile_options(-DOP_USE_SHARED)`（Windows 头文件导出宏用得到）
- [ ] STL 用 `c++_shared`（`libop_sdk.so` 依赖 `libc++_shared.so`，由 NDK 自动打包）

> ⚠️ 鸿蒙仓库 `entry/libs/<abi>/` 下的 `.so` 是 **OHOS ABI**，不能直接给 Android 用；
> 本工程用的是 `D:\QtProject` 提供的 Android 版（见上一节"SDK 已就位"）。

### 2. JNI 桥接层

在 `player_jni.cpp` 中实现 `PlayerNative` 的每个 `external`（签名可用 `javap -s` 校验）：

| Kotlin 声明 | 需要实现的 JNI 符号 | 对应 op_sdk |
| --- | --- | --- |
| `init(listener: Listener)` | `Java_com_example_oplayer_player_PlayerNative_init(JNIEnv*, jobject, jobject)` | `op_create` / `op_set_event_cb` / `op_set_video_cb` / `op_set_audio_format` |
| `destroy()` | `..._destroy` | 先停音频，再 `op_stop` + `op_destroy` |
| `attachSurface(Surface?, Int, Int): Boolean` | `..._attachSurface` | `ANativeWindow_fromSurface` |
| `resizeSurface(Int, Int)` | `..._resizeSurface` | — |
| `refreshSurface(Int, Int)` | `..._refreshSurface` | — |
| `detachSurface()` | `..._detachSurface` | — |
| `open(String?, Int, Long, Long): Int` | `..._open` | `op_open`（`op_open_options`） |
| `play()` / `pause()` / `stop()` | `..._play` / `..._pause` / `..._stop` | 同名接口 |
| `seek(Long): Int` | `..._seek` | `op_seek_ms` |
| `setSpeed(Int): Int` | `..._setSpeed` | `op_set_speed` |
| `setFilter(Int)` | `..._setFilter` | 交给渲染器 |
| `getDuration(): Long` 等查询 | `..._getDuration` 等 | `op_duration_ms` / `op_position_ms` / `op_get_width` / `op_get_height` / `op_state_of` / `op_has_video` / `op_has_audio` / `op_is_stream` / `op_is_music` / `op_is_audio_media` / `op_get_speedX10` / `op_is_mobile` |

实现要点：
- [ ] `JNI_OnLoad` 里缓存 `JavaVM`；`init` 里对 `listener` 建**全局引用**和 `onEvent` 的 `jmethodID`，`destroy` 里 `DeleteGlobalRef`
- [ ] 事件回调在 SDK 线程触发：`AttachCurrentThread` → `CallVoidMethod` → `DetachCurrentThread`，回调里不要阻塞、不要 `op_stop/op_destroy`
- [ ] 回调签名：`onEvent(IIIJJIIZZZZZLjava/lang/String;)V`
  （type, state, code, positionMs, durationMs, width, height, hasVideo, hasAudio, isStream, isMusic, isAudioMedia, message）
- [ ] OPENED 事件要在这里补查文件属性（参考鸿蒙 `player_core.cpp` 的 `OnEvent`）：`op_duration_ms / op_get_width / op_get_height / op_has_video / op_has_audio / op_is_stream / op_is_music / op_is_audio_media`
- [ ] `op_event::message` 只在回调期间有效，转 `jstring` 前先拷贝
- [ ] `attachSurface`：`ANativeWindow_fromSurface` 成功后交给渲染器；**换 Surface 前先 `ANativeWindow_release` 旧引用**
- [ ] `open`：`fd >= 0` 优先用 fd；**fd 归 Kotlin 所有，Native 不要 close**；`path` 只作扩展名提示
- [ ] `setFilter` 只是给渲染器设个原子枚举，不需要走 SDK

### 3. 视频渲染管线

- [ ] `Surface` → EGL：display / config / context / window surface；Surface 变化时销毁并重建 `EGLSurface`
- [ ] `op_frame` 是 YUV420P 紧凑布局：`Y = data`，`U = data + linesize[0]*height`，`V = U + linesize[1]*(height/2)`
- [ ] 两张纹理：Y 用 `GL_R8`，U/V 交织成一张 `RG8`（或两张 R8，二选一）
- [ ] 片元着色器做 YUV→RGB（BT.601/709 判断，可参考鸿蒙 `video_renderer.cpp`）
- [ ] 五种滤镜：0 原色 / 1 灰度 / 2 反色 / 3 暖色 / 4 冷色
- [ ] 等比缩放：顶点着色器 `uScale`，居中；surface 尺寸变化时只改视口，不重建纹理
- [ ] 保存最后一帧尺寸与纹理；`refreshSurface` 重建 window surface 后**重绘最后一帧**（暂停/旋转/退出全屏时画面比例立刻正确）
- [ ] 线程安全：渲染线程（`op_video_cb`）与 UI 线程（attach/refresh）共用 EGL context → 加锁 + 每次 `eglMakeCurrent`
- [ ] `op_frame` 只在回调期间有效，**不要存指针**；需要跨线程就 `op_frame_clone`
- [ ] 移动档没有逐帧，别做上一帧/下一帧按钮

### 4. 音频拉流与 AudioTrack

- [ ] `op_set_audio_format(p, 48000, 2)` **必须在 open 之前**调用（和渲染/重采样一起在 open 时定型）
- [ ] `AudioTrack`：`MODE_STREAM`、`48000Hz`、双声道、`ENCODING_PCM_16BIT`，buffer 用 `minBufferSize` 的整数倍
- [ ] 独立播放线程循环：`op_audio_read(buf, cap)` → `AudioTrack.write(...)`；返回 0 时 `sleep(2~5ms)`，不要忙转
- [ ] 每个 buffer 周期上报设备积压：`已写字节 - getPlaybackHeadPosition() * frameSize` 换算成 ms → `op_audio_set_device_pending_ms`
- [ ] `play/pause/stop` 同步控制 `AudioTrack.play()/pause()/flush()`；stop 时先暂停音频再 `op_stop`
- [ ] seek：先 `BeginSeek`（写静音）+ `AudioTrack.pause()/flush()`，SEEK_DONE 后预灌一小段再恢复（鸿蒙 `audio_sink.cpp` 的 gate/priming 思路）
- [ ] `release` 顺序：**停音频线程 → `op_destroy` → 释放 AudioTrack**（反过来会 use-after-free）
- [ ] 音量不归 SDK：要么对 S16 样本缩放，要么交给系统音量（鸿蒙壳已取消音量滑杆）

### 5. 与 SDK 的契约提醒

- [ ] `op_create/op_destroy` 任意线程可调，`op_destroy` 会 join 内部线程，返回后不再有回调
- [ ] `play/pause/seek/...` 都是异步投递，任意线程可调
- [ ] 回调里禁止阻塞、禁止调 `op_destroy/op_stop`（自己等自己会死锁）
- [ ] 移动档 `op_is_mobile() == 1`：视频帧队列 8、无历史、逐帧关闭；UI 不要显示逐帧按钮
- [ ] `OP_EVENT_COMPLETED` 后内核会自动回 0 重播；壳在这一步切下一集（已在 `PlayerController` 里做了）

---

## 三、联调验收清单

- [ ] 本地 mp4：打开 → 首帧 → 自动播放 → 暂停/继续 → 停止 → 进度刷新
- [ ] seek：拖动松手落点正确；双击快进/快退；连点不卡死；暂停状态下 seek 保持暂停
- [ ] 倍速：0.5x ~ 2.0x 边界；长按 2x 松开还原；流媒体禁用倍速
- [ ] 滤镜：5 档切换立即生效，恢复原色无残留
- [ ] 全屏：进入/退出、旋转、暂停时画面比例正确，控制栏位置正确
- [ ] 播放列表：多选添加、点击切集、长按删除、播完自动下一集、上/下一集按钮 enabled 状态正确
- [ ] 纯音频：黑底 + "纯音频播放中"，无 Surface 相关崩溃
- [ ] 网络流：http / rtmp 打开、缓冲、时长显示（流媒体进度条禁用）
- [ ] 错误路径：坏文件、无音视频流、编码不支持 → 中文错误弹窗
- [ ] 反复进出全屏/旋转 20 次不崩溃，`ANativeWindow` 与 fd 无泄漏
- [ ] 音画同步：长时间播放不漂移；seek 后不持续丢帧（音频延迟上报正确）
- [ ] x86_64 模拟器（AVD `Medium_Phone_API_37.0`）：装 debug 包能启动，JNI 接入后能播放
- [ ] 音频线程退出后无 `AudioTrack` 仍在写（退出应用无 crash）

调试命令：
```powershell
.\gradlew assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb logcat -s PlayerNative PlayerController OPlayerSDK

# release 校验：如果 dl.google.com 拉不到 lint 依赖，可临时跳过 lintVital
.\gradlew assembleRelease -x lintVitalAnalyzeRelease -x lintVitalReportRelease -x lintVitalRelease
```

> 环境提示：`gradle/gradle-daemon-jvm.properties` 要求 JDK 25。命令行构建若卡在 foojay 下载 JDK，
> 可先设置 `JAVA_HOME=D:\Android Studio\jbr` 再执行 Gradle（Android Studio 里直接构建不受影响）。

---

## 四、壳层与鸿蒙版的差异（有意为之）

| 项 | 鸿蒙壳 | Android 壳 |
| --- | --- | --- |
| 视频表面 | `XComponent(SURFACE)` + surfaceId | `SurfaceView` + `Surface` 对象 |
| 文件选择 | `DocumentViewPicker` + URI + `fs.openSync` | SAF `OpenMultipleDocuments` + `ParcelFileDescriptor` |
| 状态回调线程 | NAPI threadsafe function | JNI + 主线程 `Handler` |
| 全屏 | `setWindowLayoutFullScreen` + 旋转 | `WindowInsetsController` + `requestedOrientation` |
| 音量 | 已取消，恒定 1.0 | 同（交给系统音量） |
| 逐帧 | 移动档关闭 | 同（不做按钮） |

---

## 五、当前状态（2026-12-12：已全部完成）

Native 由所有者授权 AI 一次性完成，`reference-native/` 参考实现已按要求删除。

| 文件 | 内容 |
|---|---|
| `app/src/main/cpp/player_jni.cpp` | 25 个 JNI 方法 + 事件/视频/日志三路回调 + `getEnv`（Attach/Detach）+ 全局单例 `g_engine` |
| `app/src/main/cpp/video_renderer.h/.cpp` | 独立渲染线程、EGL/GLES3、YUV420P 三张 `GL_R8` 纹理、等比缩放、5 档滤镜、`refreshSurface` 重绘 |
| `app/src/main/cpp/audio_sink.h/.cpp` | `op_audio_read`（拉）→ `AudioTrack`（推），100ms 上报设备积压 |
| `app/build.gradle.kts` | `externalNativeBuild` **已开启**；`-DANDROID_STL=c++_static`；debug 双 ABI / release 仅 arm64 |
| `app/src/androidTest/.../PlayerNativeSmokeTest.kt` | 4 个端到端用例：音频播放+seek、视频渲染+滤镜、fd 打开、`PlayerController` 全链路 |

验证方式：

```powershell
.\gradlew.bat :app:assembleDebug            # 产出 lib/<abi>/liboplayer.so
.\gradlew.bat :app:connectedDebugAndroidTest # 4 个用例（模拟器/真机）
```

测试媒体由用例自己合成（WAV 手写 RIFF、MP4 用 MediaCodec+MediaMuxer），
不需要 `adb push`，也不依赖外部样本文件。