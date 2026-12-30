# AnyFREE：WLAN

# gomobile 绑定靠反射/JNI，混淆会断
-keep class io.nekohasekai.libbox.** { *; }
-keep class go.** { *; }

# WireGuard GoBackend：JNI native 方法 + VpnService 子类，名字不能动
-keep class com.wireguard.** { *; }
# WireGuard 的 NonNullForAll 引用 jsr305 注解，运行时不需要，缺了不该拦构建
-dontwarn javax.annotation.**

# Bouncy Castle：JCE provider 按类名字符串注册算法（properties 里），
# R8 看不见这些引用，裁掉或改名都会让签证书在运行时找不到算法
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
