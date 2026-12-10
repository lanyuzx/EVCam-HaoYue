import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
    // 只有 keystore/platform.jks 存在时才会创建 platform 变体。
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
        versionCode = 195
        versionName = "1.7.3-test-12101142"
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
            assets.directories.add("../assets")
            // 23 款模块随 APK 分发：构建时把源码目录打成 zip，App 里可一键升级模块。
            assets.directories.add(layout.buildDirectory.dir("generated/avmModuleAssets").get().asFile.absolutePath)
        }
    }

    // 打包前先用 NDK 编译 hook，产物替换源码目录中的旧 .so。
    tasks.register("buildAvmHookSo") {
        group = "evcam"
        description = "Compile the VF11 AVM capture hook with the NDK."
        val hookSource = rootProject.file("avm_probe/avm_litecam_hook.cpp")
        val hookOut = layout.buildDirectory.file("generated/avmHook/evcam_avm_hook.so").get().asFile
        inputs.file(hookSource)
        inputs.file(rootProject.file("avm_probe/avm_hook_points.h"))
        outputs.file(hookOut)
        doLast {
            hookOut.parentFile.mkdirs()
            // AGP 8 的 ndkDirectory 已废弃，直接从 local.properties 取。
            val props = Properties()
            rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { props.load(it) }
            val sdk = props.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME")
            ?: throw GradleException("sdk.dir/ANDROID_HOME not set")
            val ndkRoot = File(sdk, "ndk/$ndkVersion")
            val windows = System.getProperty("os.name").lowercase().contains("windows")
            val host = if (windows) "windows-x86_64" else "linux-x86_64"
            val exe = if (windows) ".cmd" else ""
            val compiler = File(ndkRoot, "toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android28-clang++$exe")
            if (!compiler.exists()) { throw GradleException("NDK compiler not found: $compiler") }
            val cmd = listOf(compiler.absolutePath, "-O2", "-Wall", "-Wextra", "-Werror",
                "-fPIC", "-shared", "-fno-exceptions", "-fno-rtti", "-nostdlib++",
                "-Wl,--no-undefined", "-o", hookOut.absolutePath,
                hookSource.absolutePath, "-ldl", "-llog")
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val log = proc.inputStream.bufferedReader().readText()
            if (proc.waitFor() != 0) { throw GradleException("hook compile failed:\n$log") }
        }
    }

    // 把模块目录打成 zip 放进 assets/。
    tasks.register("packageAvmModule") {
        group = "evcam"
        description = "Package the VF11 AVM hook Magisk module into APK assets."
        dependsOn("buildAvmHookSo")
        val outDir = layout.buildDirectory.dir("generated/avmModuleAssets/avm").get().asFile
        val zipFile = File(outDir, "evcam_avm_hook_selfheal.zip")
        val moduleDir = rootProject.file("magisk/evcam_avm_hook")
        // 加载 hook 的入口脚本：init 里实际启动的是这个 wrapper，它再 exec ecarx_avm.real。
        val wrapper = moduleDir.resolve("system/vendor/bin/ecarx_avm")
        val hookSo = layout.buildDirectory.file("generated/avmHook/evcam_avm_hook.so").get().asFile
        inputs.dir(moduleDir)
        inputs.file(hookSo)
        outputs.file(zipFile)
        doLast {
            if (zipFile.exists()) zipFile.delete()
            zipFile.parentFile.mkdirs()
            // 旧版本曾把 staging 目录留在 assets 里，这里顺手清掉，避免重复打包二进制。
            File(zipFile.parentFile, "stage").deleteRecursively()
            val entries = listOf(
                "module.prop" to moduleDir.resolve("module.prop").readText().replace("\r\n", "\n"),
                "customize.sh" to moduleDir.resolve("customize.sh").readText().replace("\r\n", "\n"),
                "service.sh" to moduleDir.resolve("service.sh").readText().replace("\r\n", "\n"))
            val out = ZipOutputStream(zipFile.outputStream())
            out.use { stream ->
                // Text entries first; scripts must be LF for Android's sh.
                for ((name, text) in entries) {
                    stream.putNextEntry(ZipEntry(name))
                    stream.write(text.toByteArray(Charsets.UTF_8))
                    stream.closeEntry()
                }
                // 预置所有候选进程名的 wrapper：Magisk 只能覆盖包内已存在的路径，
                // 所以在打包阶段把 magisk/evcam_avm_hook/system/vendor/bin 下的
                // 每个文件都收进去，开机时由 service.sh 选真正在跑的那一个。
                val binDir = moduleDir.resolve("system/vendor/bin")
                val wrappers = binDir.listFiles()
                    ?.filter { it.isFile }
                    ?.sortedBy { it.name }
                    ?: emptyList()
                val binaries = mutableListOf<Pair<String, File>>()
                for (w in wrappers) {
                    binaries += "system/vendor/bin/${w.name}" to w
                }
                binaries += "system/vendor/lib64/evcam_avm_hook.so" to hookSo
                for ((name, file) in binaries) {
                    if (!file.exists()) throw GradleException("missing module file: $file")
                    stream.putNextEntry(ZipEntry(name))
                    file.inputStream().use { input -> input.copyTo(stream) }
                    stream.closeEntry()
                }
                logger.lifecycle("AVM module: ${wrappers.size} wrapper paths packaged")
            }
        }
    }
    tasks.named("preBuild") { dependsOn("packageAvmModule") }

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
