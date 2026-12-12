# CONTRACT —— Android 壳 / Native 分工约定

本文件是这个工程的"所有权契约"。任何 AI 助手或协作者动代码前必须先读它。

> **2026-12-12 修订**：Native 层已经由所有者授权 AI 完成（JNI 桥 + EGL 渲染 +
> AudioTrack 拉流），第 1 节的"AI 不得实现 native"条款**已失效**，保留原文供追溯。
> `reference-native/` 参考实现已按要求删除，现在的 `app/src/main/cpp/` 就是唯一实现。

## 1. 角色

| 角色 | 负责 |
|---|---|
| **壳（AI 可做）** | `app/` 的 Kotlin UI、`Activity`、布局、主题、权限、SAF 选文件、进度条/播放列表交互、Gradle、`jniLibs`、`abiFilters`、签名配置、UI 侧 Mock/Fake |
| **Native** | `app/src/main/cpp/` 下所有 C/C++：JNI 桥、EGL/GLES 渲染、AudioTrack 拉流、线程 Attach/Detach、全局引用、与 `op_sdk` 的调用/状态机/错误码映射 |

~~**AI 不得实现 native**~~（已废止，2026-12-12 起 Native 已完成；后续修改仍建议由所有者决定）

## 2. 文件所有权

```text
app/src/main/java/...          ← 壳
app/src/main/res/...           ← 壳
app/build.gradle.kts           ← 构建（接口签名不能改）
app/src/main/jniLibs/<abi>/    ← 只读：.so 不许改/替换（9 个，含 libc++_shared.so）
app/src/main/cpp/              ← Native 实现（已完成）
app/src/androidTest/...        ← 端到端冒烟测试
third_party/op-sdk/include/    ← 只读：op_player.h（唯一公开头文件）
```

## 3. 接口契约（以 `PlayerNative.kt` 为准，不许改签名/包名/类名）

Kotlin `object PlayerNative` 的 external 方法（JNI 符号名 = `Java_com_example_oplayer_player_PlayerNative_<方法名>`）：

| Kotlin 声明 | JNI 参数签名 |
|---|---|
| `init(listener: Listener)` | `(Lcom/example/oplayer/player/PlayerNative$Listener;)V` |
| `destroy()` | `()V` |
| `attachSurface(Surface?, Int, Int): Boolean` | `(Landroid/view/Surface;II)Z` |
| `resizeSurface(Int, Int)` / `refreshSurface(Int, Int)` | `(II)V` |
| `detachSurface()` | `()V` |
| `open(String?, Int, Long, Long): Int` | `(Ljava/lang/String;IJJ)I` |
| `play()` / `pause()` / `stop()` / `seek(Long)` | `()I` / `()I` / `()I` / `(J)I` |
| `setSpeed(Int): Int` / `setFilter(Int)` | `(I)I` / `(I)V` |
| `getDuration(): Long` / `getPosition(): Long` | `()J` |
| `getWidth()` / `getHeight()` / `getState()` | `()I` |
| `hasVideo()` / `hasAudio()` / `isStream()` / `isMusic()` / `isAudioMedia()` / `isMobile()` | `()Z` |
| `getSpeedX10(): Int` | `()I` |

事件回调固定为：

```
onEvent(IIIJJIIZZZZZLjava/lang/String;)V
```

字段顺序见 `PlayerNative.kt` 的 `Listener`。

## 4. 实现状态（2026-12-12）

- [x] `app/src/main/cpp/player_jni.cpp`：全部 25 个方法 + 三路回调 + 线程 Attach/Detach
- [x] `app/src/main/cpp/video_renderer.*`：Surface → EGL → GLES3，YUV420P 三平面 + 5 档滤镜
- [x] `app/src/main/cpp/audio_sink.*`：AudioTrack 拉 `op_audio_read` + 设备积压回报
- [x] `app/build.gradle.kts`：`externalNativeBuild` 已开启，`-DANDROID_STL=c++_static`
- [x] `libc++_shared.so` 随 `jniLibs` 提供（SDK 是 r27c 编的），所以壳侧必须用
      `c++_static`；**不要**让 AGP 再打一份 NDK 的（会撞 "More than one file"）
- [x] `app/src/androidTest/.../PlayerNativeSmokeTest.kt`：音视频端到端冒烟测试

## 5. 规则

1. AI 动代码前先读本文件；接口以它为准。
2. 不许用 Java 逻辑绕过 native（不许换 ExoPlayer/MediaPlayer）。
3. 不许改 `app/src/main/cpp/` 里的对外契约（JNI 符号名、`PlayerNative` 签名）。
4. 改 build 配置时保持 `-DANDROID_STL=c++_static` 与 `abiFilters` 的两个 ABI 不变。
5. 每次改动列清楚：改了哪些文件、为什么、怎么验证。
6. 构建失败贴完整报错，不许猜着改。
7. 一个提交只做一件事，message 中文说明"为什么"。
