# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# Gson reads and writes these persistent models reflectively. Preserve class members and
# field names so JSON saved by earlier Asitdo versions remains readable after R8.
-keepattributes Signature
-keep class com.hoeteam.opendroidchat.data.LlmModel { *; }
-keep class com.hoeteam.opendroidchat.data.McpServer { *; }
-keep class com.hoeteam.opendroidchat.data.Conversation { *; }
-keep class com.hoeteam.opendroidchat.data.ConversationSummary { *; }
-keep class com.hoeteam.opendroidchat.data.Message { *; }
-keep class com.hoeteam.opendroidchat.data.SelectedFile { *; }
-keep class com.hoeteam.opendroidchat.data.McpCallInfo { *; }
-keep enum com.hoeteam.opendroidchat.data.LlmProvider { *; }
-keep enum com.hoeteam.opendroidchat.data.Sender { *; }
-keep class com.hoeteam.opendroidchat.data.McpSegment { *; }
-keep class com.hoeteam.opendroidchat.data.McpSegment$* { *; }
