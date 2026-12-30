package anyfree.tools.wlan

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import java.io.File
import java.util.Date

class WlanApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        val file = reportFile(this)
        val variant = if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) "调试" else "正式"
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try {
                runCatching {
                    file.writeText("${Date()} · $version · $variant · 系统接口 ${Build.VERSION.SDK_INT}\n" +
                        safeTrace(failure))
                }
            } finally {
                previous.uncaughtException(thread, failure)
            }
        }
    }
}

private fun reportFile(context: Context) = File(context.noBackupFilesDir, "last-crash.txt")

internal fun safeTrace(failure: Throwable): String = buildString {
    generateSequence(failure) { it.cause }.take(8).forEach { cause ->
        appendLine(cause.javaClass.name)
        cause.stackTrace.take(40).forEach { frame ->
            appendLine("${frame.className}.${frame.methodName}:${frame.lineNumber}")
        }
    }
}.take(32768)

internal fun lastFailure(context: Context): String {
    val trace = runCatching { reportFile(context).readText() }.getOrDefault("")
    if (Build.VERSION.SDK_INT < 30) return trace
    val exit = runCatching {
        context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(null, 0, 8).firstNotNullOfOrNull { record ->
                val reason = when (record.reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
                    ApplicationExitInfo.REASON_CRASH -> "应用崩溃"
                    ApplicationExitInfo.REASON_ANR -> "应用无响应"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "系统内存不足"
                    else -> return@firstNotNullOfOrNull null
                }
                "${Date(record.timestamp)} · $reason · ${record.status}\n"
            }
    }.getOrNull()
    return exit.orEmpty() + trace
}
