# 把 op-SDK 的 .so 链进 OPlayer，并在 x86 模拟器上跑通

> **⚠ 状态说明（2026-12-12 更新）**：本工程已经**全部实现完成**，本文是当初"手工接入"的
> 过程记录，其中几处描述已被后续改动取代，看代码时以实际文件为准：
>
> | 本文写的 | 现在的实际情况 |
> |---|---|
> | 头文件在 `app/src/main/cpp/include/op/` | 已移到 `third_party/op-sdk/include/op/` |
> | x86_64 库放 `app/src/debug/jniLibs/` | 已统一到 `app/src/main/jniLibs/<abi>/`（各 9 个） |
> | `externalNativeBuild` 先关着 | **已开启**，native 全部实现（JNI + EGL 渲染 + AudioTrack） |
> | 用 `opSdkInfo()` 探针验证 | 改成 `app/src/androidTest/.../PlayerNativeSmokeTest.kt`（4 个端到端用例） |
>
> 现状速查：`CONTRACT.md` 第 4 节。
>
> 本文仍然有效的部分：ABI/`abiFilters` 的坑、`libc++_shared.so` 不能重复、
> 16 KB 页对齐、模拟器验证 ABI 的方法、排错对照表。

> 本文所有路径、版本号、ABI 都是按你机器上的实际状态写的，可以直接照抄。
> 全程在 **PowerShell** 里操作（Android Studio 底部的 Terminal 默认就是 PowerShell）。

---

## 0. 先对齐三个事实（这决定后面每一步）

我实际检查了 `D:\桌面\op-sdk-android` 和你的工程，结论如下。

| 项目 | 实际情况 |
| --- | --- |
| SDK 提供的 ABI | **只有 `arm64-v8a` 和 `x86_64` 两套**，没有 32 位 `x86` |
| 你的模拟器 | 名为 `Medium_Phone_API_37.0`（注意结尾有 `.0`，`-avd` 要用这个名字），`abi.type=x86_64`（Google Play x86_64 镜像） |
| 所以要用的目录 | **`x86_64`**，不是 `x86` |
| `libop_sdk.so` 类型 | ELF64 / x86-64，`SONAME=libop_sdk.so` |
| 它依赖的库 | `libavcodec/avformat/avdevice/avutil/swresample/swscale/avfilter` + **`libc++_shared.so`** |
| 段对齐 | `LOAD ... Align 0x4000`，即 **16 KB 页对齐**（满足 targetSdk 35+ 的要求） |
| 本机 NDK | `28.2.13676358`（r28c），已安装 |
| 本机 CMake | `3.22.1`，已安装（正好是工程里写死的版本） |
| 构建链 | AGP `9.5.2` + Gradle `9.6.0`，`minSdk 23 / targetSdk 37` |
| 现状 | `app/build.gradle.kts` **已经**配了 `externalNativeBuild` 指向 `app/src/main/cpp/CMakeLists.txt`，里面还是默认模板 |

### 一句话方案

把一个 APK 同时打进 `arm64-v8a` 和 `x86_64` 两套 .so；模拟器是 x86_64，安装时系统只会解出 `lib/x86_64/` 那一套，所以"跑 x86 版本"是自动发生的，你不需要为模拟器单独做一个变体。

### 先记住两个坑（后面步骤会对应解决）

1. **必须显式写 `abiFilters`**。一旦启用 CMake，AGP 默认会为 4 个 ABI（`armeabi-v7a`、`arm64-v8a`、`x86`、`x86_64`）都跑一遍编译。你的 SDK 没有 armeabi-v7a 和 x86，这两路会在链接阶段报"找不到 libop_sdk.so"。
2. **`libc++_shared.so` 不能重复**。SDK 自带 r27c 的 `libc++_shared.so`，要拷进 `jniLibs`；如果 CMake 这边再用 `-DANDROID_STL=c++_shared`，AGP 会额外把 NDK r28 的那份也打包进去，报
   `More than one file was found with OS independent path 'lib/x86_64/libc++_shared.so'`。
   → 所以我们的壳用 `c++_static`（下面第 3 步）。

> ✅ 本文第 3、4 步的 CMake 和 JNI 代码，我已经用你机器上的 NDK r28c 在临时目录里对
> `x86_64` 和 `arm64-v8a` 各干跑过一次（配置 + 编译 + 链接全部通过，产物 `NEEDED`、
> 16 KB 对齐、JNI 符号导出都核对过）。所以你照着抄，CMake 这块不会撞语法/链接错误；
> 需要你现场排查的只剩 Gradle 打包和模拟器运行环境。

---

## 1. 建目录并拷贝库

### 1.1 最终结构长这样

```
D:\Android_Version_OPlayer\
└─ app\src\main\
   ├─ jniLibs\                     ← 新建：唯一存放 .so 的地方
   │  ├─ arm64-v8a\                9 个 .so
   │  └─ x86_64\                   9 个 .so
   └─ cpp\
      ├─ CMakeLists.txt            改
      ├─ native-lib.cpp            改
      └─ include\op\op_player.h    ← 新建：头文件
```

> 为什么 .so 只放 `jniLibs`、不再另建 `libs/x86_64`？
> `jniLibs/<abi>/` 既是**打包目录**也是**链接目录**。两处各放一份早晚会版本不一致，出问题极难查。

### 1.2 执行（一整段粘进 PowerShell）

```powershell
$sdk = 'D:\桌面\op-sdk-android'
$main = 'D:\Android_Version_OPlayer\app\src\main'
$jni = "$main\jniLibs"

# 建目录（已存在也不报错）
New-Item -ItemType Directory -Force -Path "$jni\arm64-v8a", "$jni\x86_64" | Out-Null
New-Item -ItemType Directory -Force -Path "$main\cpp\include\op" | Out-Null

# 拷两套 .so（每套 9 个，含 libc++_shared.so）
Copy-Item "$sdk\arm64-v8a\*.so" "$jni\arm64-v8a\" -Force
Copy-Item "$sdk\x86_64\*.so"    "$jni\x86_64\"    -Force

# 拷头文件（保留 UTF-8 BOM，别用记事本另存）
Copy-Item "$sdk\include\op\op_player.h" "$main\cpp\include\op\" -Force

# 看一眼
Get-ChildItem -Recurse "$jni" | Select-Object Directory, Name, Length | Format-Table -AutoSize
```

期望：`arm64-v8a` 9 个文件、`x86_64` 9 个文件，文件名完全一样。

### 1.3 校验一下没拷坏（可选但建议，10 秒）

```powershell
$expect = @{}
Get-Content "$sdk\SHA256SUMS.txt" | ForEach-Object {
    if ($_ -match '^([0-9a-f]{64})\s+(.+)$') { $expect[$matches[2].Trim()] = $matches[1] }
}
$bad = 0
foreach ($abi in 'arm64-v8a','x86_64') {
    Get-ChildItem "$jni\$abi\*.so" | ForEach-Object {
        $key = "$abi/$($_.Name)"
        $actual = (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower()
        if ($expect[$key] -eq $actual) { "OK   $key" } else { "BAD  $key"; $bad++ }
    }
}
"不匹配数量: $bad"
```

最后的 `不匹配数量: 0` 才算过。

---

## 2. 改 `app/build.gradle.kts`

四处改动，标注了 `// ←`。**其余行原样保留**（尤其 `compileSdk { version = release(37) }` 和 `optimization { }` 这两块是 AGP 9 的新写法，别改）。

```kotlin
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.oplayer"
    compileSdk {
        version = release(37)
    }

    // ← 新增 1：锁死 NDK 版本。不写会用 AGP 的默认版本，和你机器上装的对不上就报
    //    "NDK not configured. Download it with SDK manager."
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.example.oplayer"
        minSdk = 23
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // ← 新增 2：只编这两个 ABI。SDK 里没有 armeabi-v7a / x86。
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        // ← 新增 3：我们的 JNI 壳用静态 libc++。
        //    原因见第 0 节的坑 2：SDK 自带的那份 libc++_shared.so 由 jniLibs 提供，
        //    这里再用 c++_shared 就会有两份，直接构建失败。
        //    ⚠ 必须写在 defaultConfig 里：顶层 android.externalNativeBuild.cmake
        //      的类型是 Cmake，只有 path / version，没有 arguments（写在那儿会报
        //      "Unresolved reference 'arguments'"）。
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // ← 新增 4：打包方式。false = 不压缩、按页对齐（AGP 默认值，写出来是为了明确意图，
    //    16 KB 页对齐的库在 Android 15+ 设备上才能真正按页直接 mmap）。
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
```

---

## 3. 写 `app/src/main/cpp/CMakeLists.txt`

整个文件替换成下面这份（原来的模板注释可以全删）。

```cmake
cmake_minimum_required(VERSION 3.22.1)

project(oplayer LANGUAGES C CXX)

# ---------------------------------------------------------------------------
# 1) 定位预编译库：只有一个来源 —— jniLibs/<abi>/libop_sdk.so
#    ${ANDROID_ABI} 由 Gradle 按每个 ABI 分别传入（arm64-v8a / x86_64）
# ---------------------------------------------------------------------------
set(OP_SDK_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}")
set(OP_SDK_LIB "${OP_SDK_DIR}/libop_sdk.so")

if(NOT EXISTS "${OP_SDK_LIB}")
    message(FATAL_ERROR
        "找不到 ${ANDROID_ABI} 版本的 libop_sdk.so：${OP_SDK_LIB}\n"
        "请确认 app/src/main/jniLibs/${ANDROID_ABI}/ 下已放入 op-SDK 的 9 个 .so")
endif()

# 声明成 IMPORTED：CMake 不会去编译它，只在链接时使用，并把它写进 DT_NEEDED
add_library(op_sdk SHARED IMPORTED)
set_target_properties(op_sdk PROPERTIES
        IMPORTED_LOCATION "${OP_SDK_LIB}")

# ---------------------------------------------------------------------------
# 2) 我们自己的 JNI 壳
# ---------------------------------------------------------------------------
add_library(oplayer SHARED native-lib.cpp)

target_include_directories(oplayer PRIVATE
        "${CMAKE_CURRENT_SOURCE_DIR}/include")

target_link_libraries(oplayer
        op_sdk            # ← 关键：链上 libop_sdk.so
        android
        log)

# ---------------------------------------------------------------------------
# 3) 两个链接选项
# ---------------------------------------------------------------------------
# 16 KB 页对齐（NDK r28 起已是默认；显式写出来，换回 r27 也不会退化）
target_link_options(oplayer PRIVATE "-Wl,-z,max-page-size=16384")

# 把静态库（libc++_static.a、libgcc 等）里的符号全部隐藏，
# 避免我们这份 libc++ 和 SDK 依赖的 libc++_shared.so 互相"截胡"同名符号。
# JNIEXPORT 的符号来自本项目源文件，不会被隐藏。
target_link_options(oplayer PRIVATE "-Wl,--exclude-libs,ALL")
```

### 每段为什么这么写

- **`IMPORTED_LOCATION` 指到 `jniLibs` 里**：链接和打包用同一份文件。链接器读它的 `SONAME`（`libop_sdk.so`），成品里就记一条 `DT_NEEDED: libop_sdk.so`，运行时按名字去应用自己的 native 库目录找，正好就是 APK 里 `lib/x86_64/` 那份。
- **只链 `op_sdk`，不用把 `libav*.so` 也列进来**：`libav*.so` 是 `libop_sdk.so` 的依赖（它自己的 `DT_NEEDED` 里写着），链接我们的壳时用不到它们的符号；运行时系统加载器会顺着依赖关系自动把它们全拉起来。前提是**它们和 `libop_sdk.so` 在同一个目录**——这正是 `jniLibs/<abi>/` 干的事。
- **`if(NOT EXISTS ...)`**：这条检查的价值在于，一旦某个 ABI 你漏拷了库，报错会明确说"哪个 ABI、找了哪个路径"，而不是一句 `undefined reference to op_version()`。

---

## 4. 写 JNI 包装

### 4.1 `app/src/main/cpp/native-lib.cpp`（整文件替换）

```cpp
#include <jni.h>

#include <cstdint>
#include <cstdio>

#include "op/op_player.h"

namespace {

const char* AbiName() {
#if defined(__x86_64__)
    return "x86_64";
#elif defined(__aarch64__)
    return "arm64-v8a";
#elif defined(__i386__)
    return "x86";
#elif defined(__arm__)
    return "armeabi-v7a";
#else
    return "unknown";
#endif
}

const char* PlatformName(int32_t p) {
    switch (p) {
        case OP_PLATFORM_WINDOWS:   return "Windows";
        case OP_PLATFORM_LINUX:     return "Linux";
        case OP_PLATFORM_ANDROID:   return "Android";
        case OP_PLATFORM_HARMONYOS: return "HarmonyOS";
        default:                    return "Unknown";
    }
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_oplayer_MainActivity_stringFromJNI(JNIEnv* env, jobject /* this */) {
    return env->NewStringUTF("Hello from C++");
}

// 真正调用 SDK 的函数：调得通说明链接、打包、加载、ABI 四件事全对
extern "C" JNIEXPORT jstring JNICALL
Java_com_example_oplayer_MainActivity_opSdkInfo(JNIEnv* env, jobject /* this */) {
    int32_t major = -1;
    int32_t minor = -1;
    const op_result rc = op_version(&major, &minor);

    const int32_t platform = op_platform();   // Android 上应返回 3
    const int32_t mobile   = op_is_mobile();  // Android 上应返回 1

    char buf[256];
    std::snprintf(buf, sizeof(buf),
                  "op_sdk %d.%d (rc=%d)\nplatform=%s(%d)  mobile=%d\nbuilt for %s",
                  static_cast<int>(major), static_cast<int>(minor),
                  static_cast<int>(rc),
                  PlatformName(platform), static_cast<int>(platform),
                  static_cast<int>(mobile), AbiName());
    return env->NewStringUTF(buf);
}

// 再验一次对象生命周期（跨库 new/delete）没炸
extern "C" JNIEXPORT jstring JNICALL
Java_com_example_oplayer_MainActivity_opSelfTest(JNIEnv* env, jobject /* this */) {
    op_player* p = op_create();
    if (p == nullptr) {
        return env->NewStringUTF("op_create() 返回 null —— 加日志看 SDK 报了什么");
    }
    op_destroy(p);
    return env->NewStringUTF("op_create / op_destroy OK");
}
```

> 注意 `#include "op/op_player.h"`：头文件在 `cpp/include/op/`，`target_include_directories` 加的是 `cpp/include`，所以引用路径是 `op/op_player.h`，不要写成 `op_player.h`。

### 4.2 `app/src/main/java/com/example/oplayer/MainActivity.kt`（整文件替换）

```kotlin
package com.example.oplayer

import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import com.example.oplayer.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val info = runCatching { opSdkInfo() }.getOrElse { e ->
            Log.e(TAG, "opSdkInfo failed", e)
            "opSdkInfo 失败: ${e.message}"
        }
        val selfTest = runCatching { opSelfTest() }.getOrElse { e ->
            Log.e(TAG, "opSelfTest failed", e)
            "opSelfTest 失败: ${e.message}"
        }

        binding.sampleText.text = buildString {
            appendLine(stringFromJNI())
            appendLine(info)
            appendLine(selfTest)
        }
        Log.i(TAG, "abi info -> $info")
    }

    external fun stringFromJNI(): String
    external fun opSdkInfo(): String
    external fun opSelfTest(): String

    companion object {
        private const val TAG = "OPlayer"

        init {
            // 只 load 我们自己的壳；libop_sdk.so 及 libav*.so 由动态链接器
            // 顺着 DT_NEEDED 自动从同一个 native 库目录加载，不用手动 load。
            System.loadLibrary("oplayer")
        }
    }
}
```

> `runCatching` 包一层是为了：万一 .so 没打进包，你能在界面上直接看到 `UnsatisfiedLinkError` 的原文，而不是 App 一闪退。

---

## 5. 构建，检查 APK 里到底装了什么

```powershell
cd D:\Android_Version_OPlayer
.\gradlew.bat :app:assembleDebug
```

第一次会跑 CMake 配置 + 编译两个 ABI，耐心等 1~3 分钟。

### 5.1 看 APK 里的 `lib/`

```powershell
tar -tf .\app\build\outputs\apk\debug\app-debug.apk | Select-String '^lib/'
```

期望 **20 行**（每个 ABI 10 个：SDK 的 9 个 + 我们的 `liboplayer.so`）：

```
lib/arm64-v8a/libavcodec.so
...
lib/arm64-v8a/libop_sdk.so
...
lib/arm64-v8a/liboplayer.so
lib/x86_64/libavcodec.so
...
lib/x86_64/liboplayer.so
```

只要 `lib/x86_64/` 那 10 行齐了，模拟器就能跑。

### 5.2 确认我们的壳确实是 16 KB 对齐、且依赖写对了

```powershell
$so = Get-ChildItem -Recurse -Filter liboplayer.so .\app\build | Where-Object FullName -match 'x86_64'
$so.FullName

$re = 'D:\AndroidSDK\ndk\28.2.13676358\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe'
& $re -d $so.FullName | Select-String 'NEEDED|SONAME'
& $re -lW $so.FullName | Select-String 'LOAD'
```

期望看到（这是我在你的 NDK 上干跑后 `liboplayer.so` 的真实输出）：

```
 0x0000000000000001 (NEEDED)       Shared library: [libop_sdk.so]
 0x0000000000000001 (NEEDED)       Shared library: [libandroid.so]
 0x0000000000000001 (NEEDED)       Shared library: [liblog.so]
 0x0000000000000001 (NEEDED)       Shared library: [libm.so]
 0x0000000000000001 (NEEDED)       Shared library: [libdl.so]
 0x0000000000000001 (NEEDED)       Shared library: [libc.so]
 0x000000000000000e (SONAME)       Library soname: [liboplayer.so]

 LOAD  0x000000 0x0000000000000000 ... R E 0x4000
 LOAD  0x0a0c60 0x00000000000a4c60 ... RW  0x4000
```

三个要点：

- `NEEDED: libop_sdk.so` —— 链上了；
- **没有** `libc++_shared.so` —— 说明 libc++ 是静态链进去的，没有第二份 STL（这正是第 0 节坑 2 的解法生效了）；
- `Align 0x4000` —— 16 KB 页对齐。

> 体积提醒：debug 版 `liboplayer.so` 约 5.6 MB（静态 libc++ + 未 strip 的调试信息），
> 不用慌。release 版会 strip 并压缩，通常降到 1 MB 出头。

### 5.3 想只编 x86_64 加速迭代（可选）

```powershell
.\gradlew.bat :app:assembleDebug -Pandroid.injected.build.abi=x86_64
```

---

## 6. 在模拟器上跑起来并验证

### 6.1 启动 AVD

```powershell
# 先确认没有别的设备
& 'D:\AndroidSDK\platform-tools\adb.exe' devices

# AVD 的真实名字（结尾带 .0）：先列出来，别靠记忆
& 'D:\AndroidSDK\emulator\emulator.exe' -list-avds
# 输出：Medium_Phone_API_37.0

& 'D:\AndroidSDK\emulator\emulator.exe' -avd Medium_Phone_API_37.0 -no-snapshot-load
```

> 名字写错（比如写成 `Medium_Phone_API_37`）会得到
> `ERROR | Unknown AVD name [...]`，模拟器进程直接退出，`adb devices` 一直是空的。

（这条命令会占住当前窗口，另开一个 PowerShell 窗口做后面的操作。）

等开机完成：

```powershell
$adb = 'D:\AndroidSDK\platform-tools\adb.exe'
& $adb wait-for-device
do { Start-Sleep -Seconds 3 } until ((& $adb shell getprop sys.boot_completed).Trim() -eq '1')
"booted"
```

### 6.2 确认模拟器 ABI（这是"跑 x86 版本"的前提）

```powershell
& $adb shell getprop ro.product.cpu.abilist
```

期望包含 `x86_64`，例如 `x86_64,x86`。如果这里出现的是 `arm64-v8a`，说明你启动的是 ARM 镜像，装 x86_64 的库也跑不了。

### 6.3 安装并启动

```powershell
cd D:\Android_Version_OPlayer
& $adb install -r .\app\build\outputs\apk\debug\app-debug.apk
& $adb shell am start -n com.example.oplayer/.MainActivity
```

### 6.4 三重验证（建议都做，出问题时能立刻定位在哪一层）

**① 系统实际选了哪个 ABI**

```powershell
& $adb shell dumpsys package com.example.oplayer | Select-String 'primaryCpuAbi'
```

期望 `primaryCpuAbi=x86_64`。这一行是"系统真的加载了 x86_64 那套库"的硬证据。

**② 界面文字**

App 界面上应显示类似：

```
Hello from C++
op_sdk 1.0 (rc=0)
platform=Android(3)  mobile=1
built for x86_64
op_create / op_destroy OK
```

- `rc=0` → `OP_OK`，说明函数真的被调到了；
- `platform=Android(3)`、`mobile=1` → 说明跑的是移动档参数（队列深度 8 / 无历史帧），不是桌面档；
- `built for x86_64` → 这行是编译期 `__x86_64__` 宏判出来的，**它出现就直接证明当前进程用的是 x86_64 的 .so**。

**③ logcat**

```powershell
& $adb logcat -c
& $adb logcat OPlayer:V *:S
```

能看到 `abi info -> ...` 那一行。想看 SDK 自己的日志就把过滤放宽：`& $adb logcat | Select-String 'op_sdk|ffmpeg'`。

**④ 顺手截个图存档（可选）**

```powershell
& $adb exec-out screencap -p > .\docs\screen-x86_64.png
```

### 6.5 真机验证（同一份 APK，不用改任何东西）

插上 arm64 真机、开 USB 调试：

```powershell
& $adb devices                 # 这时会有两台：emulator-5554 和真机序列号
& $adb -s <真机序列号> install -r .\app\build\outputs\apk\debug\app-debug.apk
& $adb -s <真机序列号> shell am start -n com.example.oplayer/.MainActivity
```

界面上应变成 `built for arm64-v8a`、`primaryCpuAbi=arm64-v8a`。

---

## 7. 排错对照表

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| `e: ... build.gradle.kts:50 Unresolved reference 'arguments'` | `arguments` 写进了顶层 `android.externalNativeBuild.cmake`（类型 `Cmake`，只有 `path`/`version`） | 挪到 `defaultConfig { externalNativeBuild { cmake { arguments += "..." } } }`（见第 2 步） |
| `ERROR \| Unknown AVD name [...]`，模拟器进程直接退出 | `-avd` 名字和 `.ini` 文件名不一致（你这是 `Medium_Phone_API_37.0`） | 先 `emulator -list-avds`，用列出来的全名 |
| `More than one file was found with OS independent path 'lib/x86_64/libc++_shared.so'` | CMake 用了 `c++_shared`，AGP 又塞了 NDK 那份，和 jniLibs 里的撞了 | 保持 `-DANDROID_STL=c++_static`（第 2 步）；或改用 `c++_shared` 并从 `jniLibs` 删掉 `libc++_shared.so`（但 SDK 是 r27c 编的，版本会错配，不推荐） |
| `C/C++: ld: error: unable to find library -lop_sdk` 或 `undefined reference to 'op_version'` | `jniLibs/<abi>/libop_sdk.so` 不存在，或目录名写成 `x86`/`armeabi-v7a` | 看 CMake 的 `FATAL_ERROR` 提示的具体路径，补齐 9 个 .so |
| `java.lang.UnsatisfiedLinkError: dlopen failed: library "libop_sdk.so" not found` | .so 没进 APK，或被 `abiFilters` 过滤掉 | 用 5.1 的 `tar -tf` 确认；确认 `abiFilters` 里有该 ABI |
| `... is 32-bit instead of 64-bit` / `INSTALL_FAILED_NO_MATCHING_ABIS` | 设备 ABI 和库不匹配（比如往 x86_64 模拟器塞了 arm 库） | 按 6.2 确认真实 ABI；必要时在 AVD Manager 里重建 x86_64 镜像 |
| `dlopen failed: cannot locate symbol`（一堆 `std::__1::` 开头的） | `libc++_shared.so` 缺失或版本不对 | 确认 `jniLibs/<abi>/libc++_shared.so` 就是从 SDK 拷的那份，且和 `libop_sdk.so` 同目录 |
| `dlopen failed: library "libavcodec.so" not found` | 只拷了 `libop_sdk.so`，没拷齐 7 个 `libav*` | 重新执行 1.2，`*.so` 全拷（9 个） |
| `NDK not configured. Download it with SDK manager.` | `ndkVersion` 写错，或本机没这个版本 | 用 `28.2.13676358`（你已装的是 r28c） |
| `CMake '3.22.1' was not found in SDK` | SDK 里没装这个 CMake | SDK Manager → SDK Tools → 勾 CMake 3.22.1（你已装） |
| 构建时对 `armeabi-v7a` / `x86` 报找不到库 | 没写 `abiFilters`，AGP 按 4 个 ABI 全编 | 第 2 步的 `ndk { abiFilters += listOf("arm64-v8a","x86_64") }` |
| 编译通过但 App 闪退在 `System.loadLibrary("oplayer")` | `liboplayer.so` 依赖的某个 .so 没打包（常见是 `libc++_shared.so`） | `tar -tf` 数一下 10 个文件；或看 logcat 里 `dlopen` 的完整报错 |
| `Program type already present` / 符号冲突 | 同一个 ABI 里有两份同名 .so（比如 jniLibs 和 CMake 输出各一份） | 别在 `cpp/` 下另放 .so；CMake 只做 `IMPORTED`，不复制 |

---

## 8. 以后要维护的三件事

1. **SDK 升级**：重新执行 1.2 的拷贝 + 1.3 的校验，然后 `:app:clean :app:assembleDebug`。`CMakeLists.txt` 和 Gradle 都不用动 —— 因为路径是按 `jniLibs/<abi>` 约定的。
2. **新增 ABI**（比如以后要 32 位 x86 或 armeabi-v7a）：确保 SDK 里有该 ABI 的整套 9 个 .so，再加进 `abiFilters` 即可。**没有对应 .so 的 ABI 千万别加**，否则链接必挂。
3. **仓库体积**：两套 .so 约 22 MB，会进 APK 也会进 Git。如果在意，可以给 `app/src/main/jniLibs` 单独用 Git LFS；或者只在本地放、把 SDK 压缩包放制品库。别用 `.gitignore` 忽略掉 —— 否则别人拉下来直接编不过。

---

## 附：为什么不用 `System.loadLibrary("op_sdk")` 也可以

`liboplayer.so` 的 ELF 里有 `DT_NEEDED: libop_sdk.so` 这一条，`dlopen("liboplayer.so")` 时 Android 的链接器会按这个链条自动去**应用自己的 native 库目录**（`lib/x86_64`）里加载 `libop_sdk.so`，再顺着它的 `DT_NEEDED` 加载 `libav*.so` 和 `libc++_shared.so`。所以只要它们都在 APK 的同一个 `lib/<abi>/` 目录下，加载顺序完全不用你操心。

手动 `System.loadLibrary("op_sdk")` 也不会错，只是没必要 —— 真正决定成功的是"9 个 .so 齐全且同目录"。

---

## 附：2026-12-11 实测记录（本机、本工程）

| 检查点 | 结果 |
| --- | --- |
| `:app:assembleDebug` | BUILD SUCCESSFUL，43 tasks |
| APK 大小 | 23,857,744 B（约 22.7 MB） |
| APK 内 `lib/` 条目 | 20 个（2 ABI × 10） |
| `lib/x86_64/liboplayer.so` 的 NEEDED | `libop_sdk.so` + `libandroid/liblog/libm/libdl/libc`，**无** `libc++_shared.so` |
| 段对齐 | `Align 0x4000`（16 KB） |
| 模拟器 | `Medium_Phone_API_37.0`，`ro.product.cpu.abi=x86_64` |
| 应用 | `primaryCpuAbi=x86_64`，`secondaryCpuAbi=null` |
| 界面文本 | `op_sdk 1.0 (rc=0)` / `platform=Android(3) mobile=1` / `built for x86_64` / `op_create / op_destroy OK` |
| logcat | 无 `UnsatisfiedLinkError`、无 `dlopen failed`（仅系统 App 的 `libtextclassifier3_jni_agsa.so` 噪声，与本工程无关） |

截图：[screen-x86_64.png](screen-x86_64.png)

