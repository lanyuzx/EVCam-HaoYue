import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

val privateDir = file(System.getenv("EVCAM_PRIVATE_DIR") ?: "${System.getProperty("user.home")}/.evcam-private")
val privateConfig = Properties().apply {
    privateDir.resolve("build.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}
val legacySecret = privateConfig.getProperty("license.secret", "")
require(legacySecret.isEmpty() || legacySecret.matches(Regex("[0-9a-fA-F]{64}"))) { "Invalid legacy license key" }

android {
    namespace = "com.kooo.evcam"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    // 签名配置
    // release：普通 APK（走本地 ADB 授权）
    // platform：平台签名 APK（sharedUserId=android.uid.shell，可直接 su，无需 ADB 授权）
    // system：平台签名 APK（sharedUserId=android.uid.system，直接以 system uid 执行特权命令）
    // 只有 keystore/platform.jks 存在时才会创建 platform/system 变体。
    val platformKeystore = privateDir.resolve("platform.jks")
    fun hasSigning(flavor: String, file: File) = file.isFile &&
        listOf("storePassword", "keyAlias", "keyPassword").all { !privateConfig.getProperty("$flavor.$it").isNullOrBlank() }
    val hasPlatformKey = hasSigning("platform", platformKeystore)
    val releaseKeystore = privateDir.resolve("release.jks")
    val hasReleaseKey = hasSigning("standard", releaseKeystore)

    signingConfigs {
        if (hasReleaseKey) create("release") {
            storeFile = releaseKeystore
            storePassword = privateConfig.getProperty("standard.storePassword")
            keyAlias = privateConfig.getProperty("standard.keyAlias")
            keyPassword = privateConfig.getProperty("standard.keyPassword")
        }
        if (hasPlatformKey) {
            create("platform") {
                storeFile = platformKeystore
                storePassword = privateConfig.getProperty("platform.storePassword")
                keyAlias = privateConfig.getProperty("platform.keyAlias")
                keyPassword = privateConfig.getProperty("platform.keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "com.kooo.evcam"
        minSdk = 28
        targetSdk = 36
        versionCode = 164
        versionName = "1.7.3-test-1211-root-recovery"
        buildConfigField("String", "LEGACY_LICENSE_SECRET", "\"$legacySecret\"")


        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 车机是 arm64；原生 YUYV->NV12 只编这个 ABI。
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions += "dist"
    productFlavors {
        create("standard") {
            dimension = "dist"
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
        if (hasPlatformKey) {
            create("platform") {
                dimension = "dist"
                signingConfig = signingConfigs.getByName("platform")
                // 便于上门排查时用 dumpsys 一眼分辨装的是哪个变体
                versionNameSuffix = "-plat"
            }
            create("system") {
                dimension = "dist"
                signingConfig = signingConfigs.getByName("platform")
                versionNameSuffix = "-sys"
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures { buildConfig = true }

    sourceSets {
        getByName("main") {
            assets.srcDir("../assets")
        }
    }

}

dependencies {
    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.activity)
    implementation(libs.constraintlayout)
    implementation(libs.recyclerview)
    implementation(libs.cardview)

    // 钉钉官方 Stream SDK
    implementation("com.dingtalk.open:app-stream-client:1.3.12")

    // 飞书：使用轻量级 OkHttp WebSocket 实现，不再依赖官方 SDK

    // 网络请求和 WebSocket
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")

    // JSON 解析
    implementation("com.google.code.gson:gson:2.10.1")

    // ZXing 二维码生成
    implementation("com.google.zxing:core:3.5.1")

    // 本地 ADB 客户端：用于 App 自己启动 root 采集脚本
    implementation("com.tananaev:adblib:1.3")

    // NanoHTTPD - 轻量级 HTTP 服务器
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // Glide 图片加载库（用于缓存和优化缩略图加载）
    implementation("com.github.bumptech.glide:glide:4.16.0")
    annotationProcessor("com.github.bumptech.glide:compiler:4.16.0")

    // WorkManager 定时任务（用于保活）
    implementation("androidx.work:work-runtime:2.9.0")

    // gRPC (VHAL 信号监听)
    implementation("io.grpc:grpc-okhttp:1.62.2")
    implementation("io.grpc:grpc-stub:1.62.2")

    testImplementation(libs.junit)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.espresso.core)
}
