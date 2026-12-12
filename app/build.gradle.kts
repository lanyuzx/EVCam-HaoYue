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

// 閼奉亪鈧倸绨茬粵鎯ф倳閿涙碍瀵滈妴宀€骞嗘晶鍐ㄥ綁闁?�?缁変焦婀侀惄顔肩秿 �?妞ゅ湱娲?keystore/閵嗗秹銆庢惔蹇斿鐎靛棝鎸滄惔鎿勭礉
// 閹垫儳鍩岀亸杈╂暏閹垫儳鍩岄惃鍕亝娴犳枻绱濋幍鍙ョ瑝閸掔増澧犵捄瀹犵箖閿涘本宕查張鍝勬珤娑撳秹娓剁憰浣规暭娴狅絿鐖滈�?
//   EVCAM_PRIVATE_DIR       閸忓啯鏆熼幑顔炬窗瑜版洩绱欐妯款�?~/.evcam-private�?
//   EVCAM_PLATFORM_KEYSTORE  閺勬儳绱￠幐鍥х暰 platform 鐎靛棝鎸滄惔鎾圭熅�?
//   EVCAM_RELEASE_KEYSTORE   閺勬儳绱￠幐鍥х暰 release 鐎靛棝鎸滄惔鎾圭熅�?
fun locateKeystore(envName: String, flavor: String): File? {
    val candidates = listOfNotNull(
        System.getenv(envName)?.takeIf { it.isNotBlank() }?.let { file(it) },
        privateDir.resolve("$flavor.jks"),
        rootProject.file("keystore/$flavor.jks"),
        file("keystore/$flavor.jks")
    )
    return candidates.firstOrNull { it.isFile }
}

// 鐎靛棝鎸滄惔鎾崇槕閻椒绱崗鍫㈤獓閿涙氨顫嗛張澶愬帳缂?<flavor>.<key> �?閻滎垰顣ㄩ崣姗€�?EVCAM_<FLAVOR>_<KEY> �?閸忔粌绨虫妯款吇閸婄�?
// platform 鐎靛棝鎸滄惔鎾烩偓姘埗鐏忚鲸妲?AOSP �?platform.pk8/x509閿涘本鐖ｉ崙鍡楃槕閻礁娴愮€规矮璐?android�?
fun keystoreSecret(flavor: String, key: String, fallback: String): String {
    val envKey = "EVCAM_${flavor.uppercase()}_${key.replace(Regex("([A-Z])"), "_$1").uppercase()}"
    return privateConfig.getProperty("$flavor.$key")
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: fallback
}

android {
    namespace = "com.kooo.evcam"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    // 缁涙儳鎮曢柊宥囩�?
    // release閿涙碍娅橀�?APK閿涘牐铔嬮張顒€婀?ADB 閹哄牊娼堥敍?
    // platform閿涙艾閽╅崣鎵劮閸?APK閿涘澃haredUserId=android.uid.shell閿涘苯褰查惄瀛樺�?su閿涘本妫ら棁�?ADB 閹哄牊娼堥敍?
    //           閸氬矁鐦夋稊锔绢劮閸氬秶娈戦崠鍛讲娴犮儴顩惄?閺囨寧宕叉潪锔芥簚妫板嫯顥婃惔鏃傛暏閿涘牆顩ф妯虹棄閸︽澘娴橀敍澶堚偓?
    val platformKeystore = locateKeystore("EVCAM_PLATFORM_KEYSTORE", "platform")
    val releaseKeystore = locateKeystore("EVCAM_RELEASE_KEYSTORE", "release")
    val hasPlatformKey = platformKeystore != null
    val hasReleaseKey = releaseKeystore != null

    signingConfigs {
        if (hasReleaseKey) create("release") {
            storeFile = releaseKeystore
            storePassword = keystoreSecret("release", "storePassword", "android")
            // 閺堫剟銆嶉惄顔煎坊閺?release.jks 娑撱垹銇戦崥搴☆槻閻?platform.jks閿涘牆鍩嗛崥?platform閿涘绱濋崗婊冪俺娣囨繃瀵旀稉鈧懛娣�?
            keyAlias = keystoreSecret("release", "keyAlias", "platform")
            keyPassword = keystoreSecret("release", "keyPassword", "android")
        }
        if (hasPlatformKey) {
            create("platform") {
                storeFile = platformKeystore
                storePassword = keystoreSecret("platform", "storePassword", "android")
                keyAlias = keystoreSecret("platform", "keyAlias", "platform")
                keyPassword = keystoreSecret("platform", "keyPassword", "android")
            }
        }
    }
    logger.lifecycle(
        "EVCam signing: release=${releaseKeystore?.name ?: "MISSING"} " +
            "platform=${platformKeystore?.name ?: "MISSING"}"
    )

    defaultConfig {
        applicationId = "com.kooo.evcam"
        minSdk = 28
        targetSdk = 36
        versionCode = 259
        versionName = "1.7.3-test-12120611"
        buildConfigField("String", "LEGACY_LICENSE_SECRET", "\"$legacySecret\"")


        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 鏉烇附婧€閺?arm64閿涙稑甯悽?YUYV->NV12 閸欘亞绱潻娆庨�?ABI�?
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
            // 23 濞嗙偓膩閸ф�?APK 閸掑棗褰傞敍姘€鐑樻閹跺﹥绨惍浣烘窗瑜版洘澧﹂幋?zip閿涘瓑pp 闁插苯褰叉稉鈧柨顔煎磳缁狙勀侀崸妞尖偓?
            assets.directories.add(layout.buildDirectory.dir("generated/avmModuleAssets").get().asFile.absolutePath)
            // 鏉烇附婧€閹峰娲栭弶銉ф�?liblitecamdev.so 閸欘亞鏆€缁楋箑褰垮В鏂款嚠缂佹捁顔戦敍灞界氨閺堫剝闊╂稉宥嗗ⅵ鏉╂稑瀵橀�?
            assets.directories.add(layout.buildDirectory.dir("generated/litecamInfoAssets").get().asFile.absolutePath)
        }
    }

    // 閹垫挸瀵橀崜宥呭帥�?NDK 缂傛牞鐦?hook閿涘奔楠囬悧鈺傛禌閹广垺绨惍浣烘窗瑜版洑鑵戦惃鍕�?.so�?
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
            // AGP 8 �?ndkDirectory 瀹告彃绨惧鍐跨礉閻╁瓨甯存�?local.properties 閸欐牓鈧?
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

    /**
     * 閹跺﹨婧呴張杞扮瑐閹峰娲栭弶銉ф�?liblitecamdev.so 閸嬫氨顑侀崣閿嬬槷鐎电櫢绱濈紒鎾寸亯閸愭瑨�?assets�?
     *
     * <p>鎼存挻婀伴煬顐＄瑝閸忋儱瀵橀敍鍫濆范閸熷棗娴愭禒璁圭礉娑?hook 鏉╂劘顢戦弮鑸垫Ц dlopen 缁崵绮洪柇锝勫敜閿涘�?
     * 閸欘亝濡搁妴宀冪箹閸欐媽婧呴惃鍕氨閸掓澘绨抽張澶嬬梾�?hook 闂団偓鐟曚胶娈戞稉銈勯嚋缁楋箑褰块妴宥堢箹娑擃亙绨ㄧ€圭偠顔囨稉瀣降閵?
     *
     * <p>閻劍纭堕敍姘帥閻?tools/pull_litecamdev.sh 娴犲氦婧呴張鐑樺閸ョ偛绨遍敍灞炬杹�?
     * {@code app/litecamdev/liblitecamdev.so}閿涘苯鍟€濮濓絽鐖堕幍鎾冲瘶�?
     * 濞屸剝鏂佹惔鎾存娴犺濮熺捄瀹犵箖閿涘瓑pp 闁偓閸ョ偠绻嶇悰灞炬閹恒垺绁撮妴?
     */
    tasks.register("probeLiteCamDevSymbols") {
        group = "evcam"
        description = "Record whether the pulled liblitecamdev.so still exports the hook symbols."
        val libDir = layout.projectDirectory.dir("litecamdev").asFile
        val libFile = File(libDir, "liblitecamdev.so")
        val outDir = layout.buildDirectory.dir("generated/litecamInfoAssets/avm").get().asFile
        val outFile = File(outDir, "litecamdev_probe.txt")
        // hook 娓氭繆绂嗛惃鍕儊閸欏嚖绱皏table + getImgBuffer閿涘牅绗?avm_hook_points.h 娣囨繃瀵旀稉鈧懛杈剧�?
        val symbols = listOf(
            "_ZTVN3Mtk15LiteCameraFrameE",
            "_ZN3Mtk15LiteCameraFrame12getImgBufferEv"
        )
        inputs.files(libFile).optional()
        outputs.file(outFile)
        doLast {
            outDir.mkdirs()
            if (!libFile.exists()) {
                // 濞屸剝婀佹惔鎾虫皑娑撳秳楠囬崙鐚寸礉App 閻劏绻嶇悰灞炬閹恒垺绁寸紒鎾寸亯
                if (outFile.exists()) outFile.delete()
                logger.lifecycle("probeLiteCamDevSymbols: no app/litecamdev/liblitecamdev.so, skipped")
                return@doLast
            }
            val bytes = libFile.readBytes()
            val text = String(bytes, Charsets.ISO_8859_1)
            val present = symbols.filter { text.contains(it) }
            val missing = symbols.filterNot { present.contains(it) }
            val sb = StringBuilder()
            sb.append("source=liblitecamdev.so\n")
            sb.append("size=").append(bytes.size).append('\n')
            sb.append("symbols_required=").append(symbols.size).append('\n')
            sb.append("symbols_present=").append(present.size).append('\n')
            sb.append("compatible=").append(if (missing.isEmpty()) "true" else "false").append('\n')
            sb.append("present=").append(present.joinToString(",")).append('\n')
            sb.append("missing=").append(missing.joinToString(",")).append('\n')
            outFile.writeText(sb.toString())
            logger.lifecycle(
                "probeLiteCamDevSymbols: ${present.size}/${symbols.size} symbols, " +
                    if (missing.isEmpty()) "compatible" else "MISSING ${missing.joinToString(",")}"
            )
        }
    }

    // 閹跺﹥膩閸ф娲拌ぐ鏇熷ⅵ�?zip 閺€鎹愮�?assets/�?
    tasks.register("packageAvmModule") {
        group = "evcam"
        description = "Package the VF11 AVM hook Magisk module into APK assets."
        dependsOn("buildAvmHookSo")
        val outDir = layout.buildDirectory.dir("generated/avmModuleAssets/avm").get().asFile
        val zipFile = File(outDir, "evcam_avm_hook_selfheal.zip")
        val moduleDir = rootProject.file("magisk/evcam_avm_hook")
        // 閸旂姾娴?hook 閻ㄥ嫬鍙嗛崣锝堝壖閺堫剨绱癷nit 闁插苯鐤勯梽鍛儙閸斻劎娈戦弰顖濈箹�?wrapper閿涘苯鐣犻崘?exec ecarx_avm.real�?
        val wrapper = moduleDir.resolve("system/vendor/bin/ecarx_avm")
        val hookSo = layout.buildDirectory.file("generated/avmHook/evcam_avm_hook.so").get().asFile
        inputs.dir(moduleDir)
        inputs.file(hookSo)
        outputs.file(zipFile)
        doLast {
            if (zipFile.exists()) zipFile.delete()
            zipFile.parentFile.mkdirs()
            // 閺冄呭閺堫剚娴橀�?staging 閻╊喖缍嶉悾娆忔�?assets 闁插矉绱濇潻娆撳櫡妞ょ儤澧滃〒鍛竴閿涘矂浼╅崗宥夊櫢婢跺秵澧﹂崠鍛癌鏉╂稑鍩楅妴?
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
                // 妫板嫮鐤嗛幍鈧張澶娾偓娆撯偓澶庣箻缁嬪鎮曢惃?wrapper閿涙瓉agisk 閸欘亣鍏樼憰鍡欐磰閸栧懎鍞村鎻掔摠閸︺劎娈戠捄顖氱窞閿?
                // 閹碘偓娴犮儱婀幍鎾冲瘶闂冭埖顔岄�?magisk/evcam_avm_hook/system/vendor/bin 娑撳娈?
                // 濮ｅ繋閲滈弬鍥︽闁姤鏁规潻娑樺箵閿涘苯绱戦張鐑樻閻?service.sh 闁婀″锝呮躬鐠烘垹娈戦柇锝勭娑擃亗鈧?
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
    tasks.named("preBuild") { dependsOn("probeLiteCamDevSymbols") }


}

dependencies {
    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.activity)
    implementation(libs.constraintlayout)
    implementation(libs.recyclerview)
    implementation(libs.cardview)

    // 闁藉鎷ょ€规ɑ鏌?Stream SDK
    implementation("com.dingtalk.open:app-stream-client:1.3.12")

    // 妞嬬偘鍔熼敍姘▏閻劏浜ら柌蹇曢獓 OkHttp WebSocket 鐎圭偟骞囬敍灞肩瑝閸愬秳绶风挧鏍х暭閺?SDK

    // 缂冩垹绮剁拠閿嬬湴閸?WebSocket
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")

    // JSON 鐟欙絾鐎?
    implementation("com.google.code.gson:gson:2.10.1")

    // ZXing 娴滃瞼娣惍浣烘晸�?
    implementation("com.google.zxing:core:3.5.1")

    // 閺堫剙婀?ADB 鐎广垺鍩涚粩顖ょ窗閻劋�?App 閼奉亜绻侀崥顖氬�?root 闁插洭娉﹂懘姘�?
    implementation("com.tananaev:adblib:1.3")

    // NanoHTTPD - 鏉炲鍣虹痪?HTTP 閺堝秴濮熼崳?
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // Glide 閸ュ墽澧栭崝鐘烘祰鎼存搫绱欓悽銊ょ艾缂傛挸鐡ㄩ崪灞肩喘閸栨牜缂夐悾銉ユ禈閸旂姾娴囬敍?
    implementation("com.github.bumptech.glide:glide:4.16.0")
    annotationProcessor("com.github.bumptech.glide:compiler:4.16.0")

    // WorkManager 鐎规碍妞傛禒璇插閿涘牏鏁ゆ禍搴濈箽濞蹭紮绱?
    implementation("androidx.work:work-runtime:2.9.0")

    // gRPC (VHAL 娣団€冲娇閻╂垵�?
    implementation("io.grpc:grpc-okhttp:1.62.2")
    implementation("io.grpc:grpc-stub:1.62.2")

    testImplementation(libs.junit)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.espresso.core)
}
