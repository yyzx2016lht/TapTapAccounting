import java.util.Properties
import java.io.FileInputStream

plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("kapt")
    alias(libs.plugins.ksp)
}

val keystoreProperties = Properties()
val keystorePropertiesFile = rootProject.file("key.properties")
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}
// key.properties 是本机 signing 配置（gitignored）；缺失时跳过 release 签名，
// debug 照常可用。注意：原 release-keystore 丢失后即使重建，签名也会变化。
val hasReleaseKey = keystorePropertiesFile.exists()

// hook/relay -> 主应用 ingestion 的 token；必须和 capture-plugin 用同一个值。
// debug 默认 dev-token；release 可用同名环境变量或 gradle 属性覆盖。
val captureIngestToken = System.getenv("CAPTURE_INGEST_TOKEN")
    ?.takeIf { it.isNotBlank() }
    ?: (project.findProperty("CAPTURE_INGEST_TOKEN") as? String)?.takeIf { it.isNotBlank() }
    ?: "dev-token"

// 版本号唯一来源：根目录 version.properties（用 tools/bump-version.ps1 递增）。
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.exists()) load(FileInputStream(f))
}
val appVersionMajor = (versionProps["VERSION_MAJOR"] as? String)?.trim()?.toIntOrNull() ?: 2
val appVersionMinor = (versionProps["VERSION_MINOR"] as? String)?.trim()?.toIntOrNull() ?: 0
val appVersionPatch = (versionProps["VERSION_PATCH"] as? String)?.trim()?.toIntOrNull() ?: 0
// versionCode = major*10000 + minor*100 + patch：minor/patch 必须落在 0..99，否则会进位串号。
require(appVersionMajor >= 0 && appVersionMinor in 0..99 && appVersionPatch in 0..99) {
    "version.properties 版本号非法：$appVersionMajor.$appVersionMinor.$appVersionPatch。" +
        "versionCode 规则要求 minor / patch 都在 0..99；" +
        "patch 满 99 请用 tools/bump-version.ps1 minor，minor 满 99 请用 tools/bump-version.ps1 major。"
}
val appVersionCode = appVersionMajor * 10000 + appVersionMinor * 100 + appVersionPatch
val appVersionName = "$appVersionMajor.$appVersionMinor.$appVersionPatch"

android {
    namespace = "com.taostudio.tapaccounting"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.taostudio.tapaccounting"
        minSdk = 24
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "CAPTURE_INGEST_TOKEN", "\"$captureIngestToken\"")

        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    if (hasReleaseKey) {
        signingConfigs {
            create("release") {
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
            }
        }
    }

    buildTypes {
        getByName("debug") {
        }
        getByName("release") {
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            // sherpa-onnx 自带的 C / C++ API 动态库只给“不走 JNI”的使用者准备
            // （见 app/src/main/jniLibs/arm64-v8a/README.md）。本项目通过
            // OfflineRecognizer 走 JNI，而 libsherpa-onnx-jni.so 的 DT_NEEDED 只依赖
            // libonnxruntime.so，因此排除它们：APK 里的 native 数据少约 2.2MB（压缩后）。
            excludes += setOf(
                "**/libsherpa-onnx-c-api.so",
                "**/libsherpa-onnx-cxx-api.so",
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    configurations.configureEach {
        exclude(group = "org.jetbrains", module = "annotations-java5")
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
}

dependencies {
    val sherpaAar = file("libs/sherpa-onnx.aar")
    if (!sherpaAar.exists()) {
        throw GradleException("Missing required local dependency: ${sherpaAar.path}")
    }
    val quickjsAar = file("libs/quickjs-android.aar")
    if (!quickjsAar.exists()) {
        throw GradleException("Missing required local dependency: ${quickjsAar.path}")
    }

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.google.android.material:material:1.11.0")
    // kotlin-stdlib 版本由 Kotlin Gradle Plugin（libs.versions.toml 的 kotlin = 2.0.21）自动对齐，
    // 不要再手写 implementation("org.jetbrains.kotlin:kotlin-stdlib:x.y.z")，否则会混入两套 stdlib。

    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)

    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // 支付捕获桥接的共享契约（authority/权限/extra 常量）。
    implementation(project(":capture-contract"))

    // 待记规则执行：在应用进程内跑 AutoAccounting 云端规则（QuickJS，Apache-2.0）。
    // 规则包本身不内置 APK，运行时从插件/文件导入。
    // 使用 16KB 对齐版本（NDK r29 + max-page-size=16384 构建，避免 Android 15+ 兼容性弹窗警告）。
    implementation(files(quickjsAar))

    // 本地语音识别：显式引入 AAR，避免 fileTree 对 AAR 的处理不稳定
    // 必须是 16KB 对齐的版本（>= v1.12.x，见 k2-fsa/sherpa-onnx#2520）；
    // 旧版 libonnxruntime.so / libsherpa-onnx-*.so 只有 4KB LOAD 对齐，
    // 在 16KB 页设备上会触发系统“Android 应用兼容性”回退模式警告。
    // 当前捆绑版本：sherpa-onnx v1.13.8（arm64-v8a 段 p_align = 0x4000）。
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar"))))
    implementation(files(sherpaAar))
    implementation("org.apache.commons:commons-compress:1.24.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    // 图片记账走多模态 AI（ReceiptOcrHelper），不再需要本地 ML Kit OCR，
    // 故移除 com.google.mlkit:text-recognition-chinese 依赖（省 ~4.3MB .so + 2MB 模型 assets）。

    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.recyclerview:recyclerview:1.3.1")
    // 首启引导页的分页容器
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("com.github.PhilJay:MPAndroidChart:v3.1.0")
    implementation("com.github.yalantis:ucrop:2.2.8")
    implementation("com.kizitonwose.calendar:view:2.4.0")

    // 点击检测用的 LiteRT（原 TensorFlow Lite）。
    // 关键：org.tensorflow:tensorflow-lite（含 2.16.1/2.17.0）预编译的
    // libtensorflowlite_jni.so 只有 4KB LOAD 对齐，在 16KB 页设备上会触发
    // 系统“Android 应用兼容性”警告，且 Google Play 已要求 16KB 支持。
    // LiteRT 1.4.x 的 .so 为 16KB 对齐（p_align = 0x4000），并保留
    // org.tensorflow.lite.Interpreter / .nnapi.NnApiDelegate 包名，
    // 因此 TfClassifier / TapTfClassifier 不需要改代码。
    implementation("com.google.ai.edge.litert:litert:1.4.2")

    // Onboarding spotlight / coach mark
    implementation("com.github.takusemba:spotlight:2.0.5")

    // Markdown rendering for chat messages
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-tasklist:4.6.2")
    implementation("io.noties.markwon:linkify:4.6.2")
    implementation("io.noties.markwon:html:4.6.2")
    implementation("io.noties.markwon:image-glide:4.6.2")
    implementation("io.noties.markwon:syntax-highlight:4.6.2")
    kapt("io.noties:prism4j-bundler:2.0.0")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // 仅用于 JVM 里执行 MIGRATION_41_42 的建表 SQL，和 Room 导出的 42.json 做 schema 校验。
    testImplementation("org.xerial:sqlite-jdbc:3.45.3.0")
}
