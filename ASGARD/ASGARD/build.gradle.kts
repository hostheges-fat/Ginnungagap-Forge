import java.util.Properties
import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.hoeteam.opendroidchat"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.hostheges.asitdo"
        minSdk = 23
        targetSdk = 36
        versionCode = 21
        versionName = "0.9.2-e"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Reuse Asitdo's established signing identity for both debug and release CI artifacts.
    val asitdoKeystorePath = System.getenv("ASITDO_KEYSTORE_PATH")
    val hasAsitdoSigning = !asitdoKeystorePath.isNullOrBlank() &&
        !System.getenv("ASITDO_KEYSTORE_PASSWORD").isNullOrBlank() &&
        !System.getenv("ASITDO_KEY_ALIAS").isNullOrBlank() &&
        !System.getenv("ASITDO_KEY_PASSWORD").isNullOrBlank()

    if (hasAsitdoSigning) {
        signingConfigs {
            create("asitdoStable") {
                storeFile = file(asitdoKeystorePath!!)
                storePassword = System.getenv("ASITDO_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ASITDO_KEY_ALIAS")
                keyPassword = System.getenv("ASITDO_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // AGP 9.3+ optimization DSL enables R8 code optimization and resource shrinking.
            optimization {
                enable = true
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasAsitdoSigning) signingConfig = signingConfigs.getByName("asitdoStable")
        }

        debug {
            isDebuggable = true
            // CI debug APK remains update-compatible with the previously installed Asitdo app.
            if (hasAsitdoSigning) signingConfig = signingConfigs.getByName("asitdoStable")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }
}

// markdown-renderer 0.46.0 依赖 kotlin-stdlib 2.4.21，会把整个 classpath 抬高，
// 而我们用的 Kotlin 编译器是 2.2.x，读不了 2.4 的元数据（KotlinMetadataMismatch）。
// 这里把 kotlin-stdlib 锁回编译器版本，运行时 API 完全兼容。
configurations.configureEach {
    resolutionStrategy {
        force("org.jetbrains.kotlin:kotlin-stdlib:2.2.10")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.2.10")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.2.10")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        // Compose 稳定性配置：列表项里的 Message/Color/Modifier 等无法被自动推断为稳定，
        // 开启强跳过后，未变化的消息气泡会真正跳过重组（对长对话滚动与流式输出很关键）
        freeCompilerArgs.addAll(
            "-P",
            "plugin:androidx.compose.compiler.plugins.kotlin:strongSkipping=true"
        )
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    // androidTest 不会继承 implementation 的 BOM 约束，因此这里必须再声明一次
    androidTestImplementation(platform(libs.androidx.compose.bom))
    // Match the app APK: the Markdown renderer resolves Material 3 to 1.3.1, while BOM 2024.04.01 constrains androidTest to 1.2.1.
    // ModalBottomSheet moved to common source in 1.3.0; compiling tests against 1.2.1 produces a runtime NoSuchMethodError.
    androidTestImplementation(libs.androidx.material3)
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
    implementation(libs.androidx.navigation.compose)

    // ViewModel Compose 扩展
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    // DataStore (配置存储)
    implementation(libs.androidx.datastore.datastore.preferences6)

    // JSON 序列化/反序列化 (用于 DataStore 存储复杂对象)
    implementation(libs.com.google.code.gson.gson6)

    // LLM API 网络请求 (Ktor 客户端)
    implementation(libs.io.ktor.ktor.client.core6)
    implementation(libs.io.ktor.ktor.client.android6)
    implementation(libs.io.ktor.ktor.client.content.negotiation6)
    implementation(libs.io.ktor.ktor.serialization.kotlinx.json6)

    // Ktor 2.3.11 brings slf4j-api 1.7.x. Pair it with the same-version NOP binding so R8 sees the optional StaticLoggerBinder; this app intentionally does not emit SLF4J logs.
    runtimeOnly("org.slf4j:slf4j-nop:1.7.36")

    // Markdown 渲染：改用 Compose 原生的 multiplatform-markdown-renderer
    // - -m3：Material 3 主题
    // - -code：代码块语法高亮（Highlights）
    // - -coil3：Markdown 内图片加载
    implementation(libs.multiplatform.markdown.renderer)
    implementation(libs.multiplatform.markdown.renderer.m3)
    implementation(libs.multiplatform.markdown.renderer.code)
    implementation(libs.multiplatform.markdown.renderer.coil3)
    // Compose-native inline and block LaTeX; keep the append-only Markdown parser.
    implementation(libs.latex.renderer)

    implementation(libs.androidx.material.icons.core)
    implementation(libs.androidx.material.icons.extended)

    // AppCompat (用于 AppCompatDelegate.setApplicationLocales 多语言支持)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.metrics.performance)
}
