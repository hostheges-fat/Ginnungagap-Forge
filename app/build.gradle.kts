import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("app.cash.paparazzi")
}

val buildTime = providers.gradleProperty("wlanBuildEpoch").orNull?.let { Instant.ofEpochSecond(it.toLong()) }
    ?: Instant.now()
val buildNumber = buildTime.epochSecond - Instant.parse("2020-01-01T00:00:00Z").epochSecond
require(buildNumber in 2L..2_100_000_000L)

android {
    namespace = "anyfree.tools.wlan"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "anyfree.tools.wlan"
        minSdk = 26
        targetSdk = 35
        versionCode = buildNumber.toInt()
        versionName = DateTimeFormatter.ofPattern("yyyy.MMdd.HHmmss").withZone(ZoneOffset.UTC).format(buildTime)
        // 个人手机是 arm64；只打一个架构，libbox 体积直接少四分之三
        ndk {
            abiFilters += (findProperty("abi") as String? ?: "arm64-v8a")
        }
    }

    buildTypes {
        release {
            // 正式版开 R8：dex 从约 32MB 压下来，启动和常驻都轻；
            // libbox/WireGuard/BC 的 keep 规则在 proguard-rules.pro，改名会断 JNI/JCE
            val shrink = providers.gradleProperty("wlanSkipShrink").orNull != "true"
            isMinifyEnabled = shrink
            isShrinkResources = shrink
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        jniLibs {
            // WireGuard 内核 .so 安装时解出，GoBackend 才加载得到
            useLegacyPackaging = true
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    debugImplementation("androidx.compose.ui:ui-tooling")
    // WireGuard 官方 tunnel 库（Apache-2.0）：GoBackend 用户态内核
    implementation("com.wireguard.android:tunnel:1.0.20250531")
    // sing-box 三合一内核（GPL-3.0-or-later）。AAR 115MB 不进仓库，
    // scripts/fetch-libbox.sh 按固定版本下载校验后放这里。
    implementation(files("libs/libbox.aar"))
    implementation(project(":core"))
    // 本地 CA/叶子证书签发（安卓自带 BC 被裁剪）；桌面端同库可复用
    implementation("org.bouncycastle:bcprov-jdk18on:1.77")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.77")
    // 二维码图片导入解码（Apache-2.0，纯 Java，不用相机权限）
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}

// Proton 下载文件名带浏览器流水号（...-JP-FREE-3.conf），
// 进包前洗成干净节点名 JP-FREE-3.conf，连接页列表直接能看。
val copyPrivateVpnConfigs = tasks.register<Copy>("copyPrivateVpnConfigs") {
    from(rootProject.file("private-vpn/proton-free")) {
        include("*.conf")
        rename { name ->
            Regex("-([A-Z]{2}-FREE-\\d+)\\.conf$").find(name)
                ?.let { "${it.groupValues[1]}.conf" } ?: name
        }
        into("vpn-configs")
    }
    into(layout.buildDirectory.dir("generated/private-vpn-assets"))
}

// 私人配置（Proton 免费节点）构建时从 private-vpn/ 生成 assets，
// 只进用户自己的包：源码和 GitHub 不带私钥。构建环境没有
// private-vpn/ 时生成空目录，照常构建、只是没有内置节点。
// 原先只给 merge Assets 挂了 dependsOn，release 的 lint vital
// 模型任务也读这份 assets 却没声明依赖，assembleRelease 被
// Gradle 隐式依赖校验拦死、正式包出不来。读 assets 的任务
// （merge 与各 lint 模型）统一挂上 copy 依赖。
android {
    sourceSets {
        getByName("main") {
            assets.srcDir(layout.buildDirectory.dir("generated/private-vpn-assets"))
        }
    }
}
tasks.matching {
    (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
        it.name.contains("Lint")
}.configureEach { dependsOn(copyPrivateVpnConfigs) }

tasks.register("printTestCp") {
    // classpath 里的 classes.jar 只由 bundle 任务刷新，assembleDebug 不跑它；
    // 不挂依赖时截图/手动单测会拿旧 jar 渲染旧界面还报通过（2026-12-28 实测）
    dependsOn("bundleDebugClassesToRuntimeJar", "compileDebugUnitTestKotlin")
    doLast {
        val t = tasks.getByName<Test>("testDebugUnitTest")
        println("CP=" + t.classpath.files.joinToString(":"))
        println("PROPS=" + t.systemProperties)
    }
}
