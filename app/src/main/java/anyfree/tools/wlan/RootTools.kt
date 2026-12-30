package anyfree.tools.wlan

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

internal fun shouldEnableWifi(optIn: Boolean, wifiEnabled: Boolean?, airplaneMode: Boolean?): Boolean =
    optIn && wifiEnabled == false && airplaneMode == false

internal fun openWifiPanel(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 29 && runCatching {
            context.startActivity(Intent(Settings.Panel.ACTION_WIFI))
        }.isSuccess) return true
    return runCatching { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }.isSuccess
}

internal object RootTools {
    private enum class Action(val command: String) {
        WIFI("/system/bin/svc wifi enable"),
        EXEMPT("/system/bin/cmd deviceidle whitelist +anyfree.tools.wlan"),
        RESTORE("/system/bin/cmd deviceidle whitelist -anyfree.tools.wlan")
    }

    private val lock = Mutex()
    private val opening = MutableStateFlow(false)
    val openingWifi = opening.asStateFlow()
    private fun prefs(context: Context) = context.getSharedPreferences("root_tools", Context.MODE_PRIVATE)
    fun autoWifi(context: Context) = prefs(context).getBoolean("wifi", false)
    fun panelOnOpen(context: Context) = prefs(context).getBoolean("wifi_panel", true) && !autoWifi(context)

    fun setPanelOnOpen(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("wifi_panel", enabled && !autoWifi(context)).apply()
    }

    private fun airplaneMode(context: Context) = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) != 0
    }.getOrNull()

    fun needsPanel(context: Context): Boolean {
        if (!panelOnOpen(context)) return false
        val state = runCatching { context.applicationContext.getSystemService(WifiManager::class.java)?.wifiState }.getOrNull()
        return state == WifiManager.WIFI_STATE_DISABLED && airplaneMode(context) == false
    }
    fun batteryManaged(context: Context) = prefs(context).getBoolean("battery", false)

    private fun runAction(context: Context, action: Action): Boolean = runCatching {
        val process = ProcessBuilder("su", "-c", action.command)
            .redirectOutput(File("/dev/null")).redirectErrorStream(true).start()
        try {
            process.outputStream.close()
            val ok = process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0
            if (ok) RootBlock.refresh(context, retry = true)
            ok
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }.getOrDefault(false)

    suspend fun changeBattery(context: Context, exempt: Boolean): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val before = KeepAlive.read(context)
            if (before == KeepAliveState.Unknown || (!exempt && !batteryManaged(context))) return@withLock false
            val target = if (exempt) KeepAliveState.Exempt else KeepAliveState.NotExempt
            if (before != target) {
                if (!runAction(context, if (exempt) Action.EXEMPT else Action.RESTORE)) return@withLock false
                if (KeepAlive.read(context) != target) return@withLock false
            } else if (exempt) return@withLock true
            prefs(context).edit().putBoolean("battery", exempt).commit()
        }
    }

    suspend fun setAutoWifi(context: Context, enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            if (enabled && !enableWifiIfNeeded(context, true)) return@withLock false
            prefs(context).edit().putBoolean("wifi", enabled).commit()
        }
    }

    suspend fun onOpen(context: Context): Boolean = withContext(Dispatchers.IO) {
        lock.withLock { enableWifiIfNeeded(context, autoWifi(context)) }
    }

    private suspend fun enableWifiIfNeeded(context: Context, optedIn: Boolean): Boolean {
        if (!optedIn) return true
        val manager = context.applicationContext.getSystemService(WifiManager::class.java) ?: return false
        val enabled = runCatching { manager.isWifiEnabled }.getOrNull()
        val airplane = airplaneMode(context)
        if (!shouldEnableWifi(optedIn, enabled, airplane)) return enabled == true || airplane == true
        opening.value = true
        try {
            if (!runAction(context, Action.WIFI)) return false
            repeat(20) {
                delay(200)
                if (runCatching { manager.isWifiEnabled }.getOrDefault(false)) return true
            }
            return false
        } finally {
            opening.value = false
        }
    }
}
