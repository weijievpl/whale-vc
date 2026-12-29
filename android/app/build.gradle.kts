plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/** Build metadata shown in Settings so screenshots can be tied to the exact APK source. */
fun gitBuildMetadata(): String = try {
    val repo = rootProject.projectDir.parentFile
    val revision = ProcessBuilder("git", "rev-parse", "--short=8", "HEAD")
        .directory(repo).redirectErrorStream(true).start()
        .inputStream.bufferedReader().readText().trim()
    val dirty = ProcessBuilder("git", "status", "--porcelain")
        .directory(repo).redirectErrorStream(true).start()
        .inputStream.bufferedReader().readText().isNotBlank()
    if (revision.isBlank()) "unknown" else revision + if (dirty) "+dirty" else ""
} catch (_: Exception) {
    "unknown"
}

val gitBuildMetadata = gitBuildMetadata()

// ── 正式 Release 签名：只从环境变量注入（fail-closed，零密钥进仓库）───────────
// 三态语义（防止「半残配置」悄悄产出未签名包、或静默回退 debug 签名）：
//   1) 4 个环境变量全部非空 → 绑定 release 签名，且 keystore 文件必须真实存在；
//   2) 部分非空（1–3 个）   → 配置期直接 error，绝不产出半残包；
//   3) 4 个全空             → release 保持未签名，**绝不静默回退 debug 签名**，
//                             也不影响 assembleProdDebug / assembleDesignDebug / 单测。
val releaseKeystorePath = System.getenv("WHALEVC_KEYSTORE_PATH").orEmpty()
val releaseKeystorePassword = System.getenv("WHALEVC_KEYSTORE_PASSWORD").orEmpty()
val releaseKeyAlias = System.getenv("WHALEVC_KEY_ALIAS").orEmpty()
val releaseKeyPassword = System.getenv("WHALEVC_KEY_PASSWORD").orEmpty()
val releaseSigningProvidedCount = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).count { it.isNotBlank() }

if (releaseSigningProvidedCount in 1..3) {
    error("正式签名环境变量不完整，需同时提供 WHALEVC_KEYSTORE_PATH/PASSWORD/ALIAS/KEY_PASSWORD")
}

android {
    namespace = "com.rvc.app"
    compileSdk = 37
    buildToolsVersion = "35.0.0"
    ndkVersion = "28.0.13004108"

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    defaultConfig {
        applicationId = "com.whalevc.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 262
        versionName = "0.9.10"
        buildConfigField("String", "GIT_BUILD_METADATA", "\"$gitBuildMetadata\"")
        buildConfigField("boolean", "DESIGN_BUILD", "false")

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                abiFilters += listOf("arm64-v8a")
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    // ── 发行版本 ────────────────────────────────────────────────────────────
    // prod   : 正式版，包名 com.whalevc.app，应用名「鲸变」
    // design : UI/功能并行测试版，包名 com.whalevc.design，应用名「鲸变 UI」，
    //          可与正式版同时安装在一台手机上，互不覆盖。
    flavorDimensions += "edition"
    productFlavors {
        create("prod") {
            dimension = "edition"
        }
        create("design") {
            dimension = "edition"
            applicationId = "com.whalevc.design"
            versionNameSuffix = "-ui"
            resValue("string", "app_name", "鲸变 UI")
            buildConfigField("boolean", "DESIGN_BUILD", "true")
        }
    }

    // 正式发布签名：只有 4 个环境变量齐全时才创建，口令/路径永不写进仓库。
    // CI 由 .github/workflows/release.yml 把 Secrets 解码成临时 .jks 后经 env 注入。
    signingConfigs {
        if (releaseSigningProvidedCount == 4) {
            val keystoreFile = file(releaseKeystorePath)
            if (!keystoreFile.isFile) {
                error("WHALEVC_KEYSTORE_PATH 指向的 keystore 不存在：$releaseKeystorePath")
            }
            create("release") {
                storeFile = keystoreFile
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 环境变量缺失时保持未签名（绝不回退 debug 签名，避免「看着能装、实际换签名」）。
            if (releaseSigningProvidedCount == 4) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // 启用 jniLibs 压缩打包以显著减小 APK 与 OTA 下载体积（M3 实测 Release 约 18.6 MiB）。
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
        prefab = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation("io.github.kyant0:backdrop-android:2.0.0")
    implementation("com.google.oboe:oboe:1.9.3")
    // Stable AndroidX window-size API and v1.0 visual foundation candidates.
    implementation(libs.material3WindowSizeClass)
    implementation(libs.haze)
    implementation(libs.materialKolor)
    implementation(libs.capsule)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20160810")

    // onnxruntime-android-qnn 1.22.0（含 QNNExecutionProvider）
    // 原生库直接放在 jniLibs（libonnxruntime.so / libonnxruntime4j_jni.so），
    // 这里只引 Java 绑定，避免与 aar 内同名 .so 冲突。
    implementation(files("libs/onnxruntime-qnn-1.22.0.jar"))
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // Compose 运行时(Compose Multiplatform 的 androidx 映射,由 Miuix 传递依赖带入,
    // 这里显式声明 android 平台变体)
    implementation("androidx.activity:activity-compose:1.9.3")
    // 【v0.3.6】页面切换动画（AnimatedContent / fadeIn / slideInVertically）。
    // 之前靠 Miuix 传递依赖侥幸可用，但 togetherWith 这类 infix 扩展解析不到，
    // 显式声明让它成为直接依赖，版本对齐 compose bom。
    implementation("androidx.compose.animation:animation:1.7.6")
    // ViewModel(Compose 集成:viewModel() + collectAsStateWithLifecycle 等)
    implementation("androidx.lifecycle:lifecycle-runtime:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.savedstate:savedstate:1.2.1")
    // Miuix 0.9.3 Overlay 组件(OverlayDialog 等)内部 NavigationBackHandler 依赖
    // LocalNavigationEventDispatcherOwner;显式声明以在根组件提供(版本与 miuix 传递一致)
    implementation("androidx.navigationevent:navigationevent-compose:1.1.2")

    // Miuix(HyperOS 风格组件库,Apache-2.0)
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.9.3")
}