// 纯 Kotlin/JVM 核心：零安卓依赖。未来 Windows 11 用 Kotlin/JVM 桌面端
// (或 KMP) 直接复用本模块的规则引擎；平台层只做证书/代理/通道。
buildscript {
    repositories { mavenCentral(); google() }
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.21") }
    configurations.classpath {
        resolutionStrategy { force("com.google.code.gson:gson:2.10.1") }
    }
}
apply(plugin = "org.jetbrains.kotlin.jvm")
dependencies { add("testImplementation", "junit:junit:4.13.2") }
