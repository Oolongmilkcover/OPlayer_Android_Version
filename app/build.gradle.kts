// =============================================================================
//  app/build.gradle.kts —— 构建配置（这个文件决定"谁能编进来、怎么打包"）
//
//  读这个文件时按这个顺序看：
//    1. namespace / compileSdk / ndkVersion  → 这套代码按什么版本编
//    2. defaultConfig                        → 全局默认：ABI、STL、JNI 参数
//    3. buildTypes                           → debug 加 x86_64，release 只留 arm64
//    4. externalNativeBuild                  → CMake 入口（已开启）
//    5. dependencies                         → 纯 Kotlin/AndroidX，没有 native 依赖
//
//  native 侧产物：lib/<abi>/liboplayer.so
//    = player_jni.cpp（JNI 桥）+ video_renderer.cpp（EGL/GLES）+ audio_sink.cpp（AudioTrack）
// =============================================================================
plugins {
    alias(libs.plugins.android.application)
}

android {
    // 代码里的包名（R 类、BuildConfig 都用它）。和 applicationId 可以不同，
    // 这里保持一致，省得两个概念打架。
    namespace = "com.example.oplayer"

    // 编译用的 SDK。AGP 9 的新写法：release(37) = API 37。
    // 注意它只影响"编译时能看到哪些 API"，不决定运行设备。
    compileSdk {
        version = release(37)
    }

    // 显式钉住 NDK 版本。不写的话 AGP 会去用它自带的默认版本，
    // 本机没装就报 "NDK not configured. Download it with SDK manager."
    // 本机装的是 r28c；r28 起 .so 默认按 16KB 页对齐（targetSdk 35+ 的要求）。
    ndkVersion = "28.2.13676358"

    defaultConfig {
        // 安装到设备上的唯一标识（可以随便改；改了等于装了另一个 App）
        applicationId = "com.example.oplayer"
        // 最低支持版本。低于它的设备装不上。op-SDK 本身要求 >= 21。
        minSdk = 24
        // 目标版本。影响系统给你的兼容行为；也是上架要求的那个"targetSdk"。
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // ---- ABI 过滤 ----
        // 正式包只带 arm64-v8a（真机）。x86_64 由下面的 debug 块追加（模拟器）。
        // 这个过滤同时决定两件事：
        //   a) 哪些 ABI 要编 liboplayer.so（CMake 按 ABI 分别跑一遍）
        //   b) 哪些 ABI 的 .so 会被打进 APK
        // 不写的话 AGP 默认按 4 个 ABI 全编（armeabi-v7a/arm64-v8a/x86/x86_64），
        // 而 jniLibs 里只有两套库，另外两个 ABI 会在链接阶段报找不到 libop_sdk.so。
        ndk { abiFilters += "arm64-v8a" }

        // ---- C++ 运行时（STL）选择 ----
        // 必须用静态 libc++，原因：
        //   jniLibs/<abi>/ 里已经放了 op-SDK 自带的 libc++_shared.so（r27c 编的），
        //   libop_sdk.so 的 DT_NEEDED 依赖它。
        //   如果这里用默认的 c++_shared，AGP 会再把 NDK r28c 的那份也打进 APK，
        //   两个同名 libc++_shared.so 撞车 → 构建直接失败：
        //     More than one file was found with OS independent path
        //     'lib/x86_64/libc++_shared.so'
        // 用 c++_static 后我们的 liboplayer.so 自带 libc++，不再额外产生 .so，
        // 而 SDK 需要的那份仍由 jniLibs 提供，两边互不干扰。
        // 备注：arguments 必须写在 defaultConfig 的 externalNativeBuild 里；
        //       顶层 android.externalNativeBuild.cmake 只有 path/version。
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }

    buildTypes {
        // debug：模拟器（x86_64）+ 真机（arm64）都要能装，所以两个 ABI 都带上。
        // buildType 里的 abiFilters 会覆盖 defaultConfig 的同名设置。
        debug {
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        // release：只留 arm64，APK 体积小一半（两套 .so 约 22MB）。
        release {
            ndk { abiFilters += "arm64-v8a" }
            // AGP 9 的 release 优化：开启代码优化 + 保留这几个包的类名（默认混淆策略）
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }

    // Kotlin/Java 的字节码目标版本。和 native 无关，别和 C++ 标准搞混。
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    // ---- CMake 接入（已开启）----
    // AGP 会为每个 ABI 跑一次 CMake：
    //   configureCMake → buildCMake → mergeNativeLibs → 和 jniLibs 一起打进 APK
    // 产物：lib/<abi>/liboplayer.so（我们的 JNI 桥 + 渲染 + 音频）
    // 注意：path 是唯一入口，改这里等于换整个 native 工程。
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // 打开 ViewBinding：让 MainActivity 能用 binding.videoSurface 这种写法，
    // 而不用 findViewById + 强制转换。
    buildFeatures {
        viewBinding = true
    }
}

// 没有 native 依赖，全是纯 Kotlin 的 UI 库。
// ViewBinding 的 ActivityPlayerBinding 也是构建时生成的，不在这里声明。
dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
