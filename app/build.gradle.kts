import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.pod.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.pod.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        // 协议版本由构建配置注入，About 页不手写。
        buildConfigField("int", "PROTOCOL_VERSION", "4")
        // core 后端开关：M2（含 Backfill）验收完成，debug 默认 real；
        // 预览/离线 UI 开发可显式 -PpodCoreBackend=fake；release 恒为 real（下方覆盖）。
        val coreBackend = (project.findProperty("podCoreBackend") as String?)
            ?.trim()?.lowercase()
            ?.takeIf { it == "fake" || it == "real" }
            ?: "real"
        buildConfigField("String", "CORE_BACKEND", "\"$coreBackend\"")
    }

    // Release 签名材料不进仓库：构建时从环境变量读取（keystore 在 project-save/pod-app-android/keys）。
    // 未提供时 release 仍可构建为未签名包，便于 CI 校验；正式候选必须设置下列 4 个变量。
    val releaseStorePath = System.getenv("POD_RELEASE_STORE_FILE").orEmpty().trim()
    val releaseStorePassword = System.getenv("POD_RELEASE_STORE_PASSWORD").orEmpty()
    val releaseKeyAlias = System.getenv("POD_RELEASE_KEY_ALIAS").orEmpty().trim()
    val releaseKeyPassword = System.getenv("POD_RELEASE_KEY_PASSWORD").orEmpty()

    buildTypes {
        getByName("debug") {
            // 与旧 app（com.pod.app）并存安装用。
            applicationIdSuffix = ".dev"
        }
        getByName("release") {
            // 仅用于 R8 发布包的并行安装验证（-PpodReleaseIdSuffix=.r8check）；正式候选不传，包名保持 com.pod.app。
            (project.findProperty("podReleaseIdSuffix") as String?)
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it.startsWith(".") }
                ?.let { applicationIdSuffix = it }
            // M3 发布：只留 arm64-v8a（JNA 多 ABI 由 abiFilters 过滤），R8 + 资源压缩。
            ndk {
                abiFilters.clear()
                abiFilters += "arm64-v8a"
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            buildConfigField("String", "CORE_BACKEND", "\"real\"")
            if (releaseStorePath.isNotEmpty() && releaseStorePassword.isNotEmpty() &&
                releaseKeyAlias.isNotEmpty() && releaseKeyPassword.isNotEmpty()
            ) {
                signingConfigs.create("release") {
                    storeFile = File(releaseStorePath)
                    storePassword = releaseStorePassword
                    keyAlias = releaseKeyAlias
                    keyPassword = releaseKeyPassword
                }
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // About 页版本号/协议号与 debug 性能探针都要读 BuildConfig。
        buildConfig = true
    }

    testOptions {
        // JVM 单测直接跑 markdown 解析器（其 AAR 里可能引用 android.util.Log 等桩），
        // 未 mock 的 Android 方法返回默认值而不是抛 "Method not mocked"。
        unitTests.isReturnDefaultValues = true
        // 单测文案解析器直接读取 res/values/strings*.xml；把目录位置传给测试 JVM。
        unitTests.all { test ->
            test.systemProperty("pod.stringsDir", file("src/main/res/values").absolutePath)
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    // markdown-renderer 把 Compose 声明在 runtime（implementation）作用域，不会出现在消费者
    // compileClasspath 上；它的公开签名（Modifier / ScrollState / MaterialTheme……）要求应用
    // 自己显式声明这三项。版本由 BOM 统一，material3 单独抬到库构建版本，见 libs.versions.toml。
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    // UniFFI 生成的 Kotlin 绑定运行期（com.pod.core）；Android 必须用 @aar 版本，
    // 普通 jar 只有 linux-*/ 原生库，在 Android 上会找不到 JNA dispatcher。
    implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")

    // 富内容（Markdown / GFM 表格 / 代码高亮 / LaTeX 公式，无 WebView）。
    // 运行时带入 latex-renderer、codehighlight、diagram、coil3、ktor3；版本锁定 1.6.3，
    // 对应 compileSdk 36 + Kotlin 2.4.x + Compose 1.11.x（spike 实测）。
    implementation(libs.markdown.renderer)
    // 附件图片缩略图/查看器：版本与 markdown-renderer 运行时传递的 Coil 3.5.0 对齐，
    // 仅让编译期可见（APK 运行时原本就已包含）；附件下载仍只走 core，不走 Coil 网络。
    implementation("io.coil-kt.coil3:coil-compose:3.5.0")

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
}
