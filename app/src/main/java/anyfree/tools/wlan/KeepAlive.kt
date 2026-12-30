package anyfree.tools.wlan

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

internal data class LiveTunnel(val engine: LastEngine, val sinceMs: Long) {
    fun age(nowMs: Long): String {
        val minutes = (nowMs - sinceMs).coerceAtLeast(0L) / 60_000L
        return when {
            minutes == 0L -> "不足 1 分钟"
            minutes < 60L -> "$minutes 分钟"
            minutes < 1440L -> "${minutes / 60} 小时 ${minutes % 60} 分"
            else -> "${minutes / 1440} 天 ${minutes / 60 % 24} 小时"
        }
    }
}

/**
 * 后台保活有没有被系统放行。
 *
 * 通道是前台服务，系统 Doze 一般不杀；但没进电池优化白名单时，
 * 厂商的后台管理（荣耀等）仍可能把进程清掉，拦截和全开就静默停了，
 * 还看不出原因。所以只在明确没放行时露一行，放行后自动消失；
 * 读不到就不猜、不打扰（截图/异常环境也别冒出一行假警告）。
 */
sealed interface KeepAliveState {
    /** 已进电池优化白名单。 */
    data object Exempt : KeepAliveState

    /** 没放行，后台可能被系统/厂商清掉。 */
    data object NotExempt : KeepAliveState

    /** 读不到，不猜。 */
    data object Unknown : KeepAliveState
}

internal fun restoreLabel(last: LastEngine): String = when (last) {
    LastEngine.NONE -> "无恢复记录"
    LastEngine.LOCAL -> "恢复直连"
    LastEngine.SINGBOX -> "恢复智能分流"
    LastEngine.WIREGUARD -> "恢复 WireGuard"
}

internal enum class GuardHint(val title: String, val detail: String) {
    LOCKDOWN("直连被系统锁定", "在 VPN 设置中关闭阻止无 VPN 连接，或改用智能分流。"),
    BACKGROUND("后台活动受限", "在应用信息的电池设置中允许后台运行，避免息屏后通道中断。"),
    BATTERY("电池优化仍开启", "如果息屏后经常断开，可允许本应用不受电池优化限制。"),
    NOTICE("通道通知不可见", "允许通知后，无需打开应用就能查看状态或断开。")
}

internal enum class StandbyPolicy(val label: String) {
    OFF("未开启"), ENABLED("已开启"), EXEMPT("本应用已豁免"), LIMITED("息屏时可能限网")
}

internal fun standbyPolicy(enabled: Boolean?, exempt: Boolean?): StandbyPolicy? = when {
    enabled == null -> null
    !enabled -> StandbyPolicy.OFF
    exempt == true -> StandbyPolicy.EXEMPT
    exempt == false -> StandbyPolicy.LIMITED
    else -> StandbyPolicy.ENABLED
}

internal fun guardHint(alwaysOn: AlwaysOnInfo?, restricted: Boolean?, battery: KeepAliveState,
    notification: NoticePermissionState): GuardHint? = when {
    alwaysOn?.engine == LastEngine.LOCAL && alwaysOn.lockdown -> GuardHint.LOCKDOWN
    restricted == true -> GuardHint.BACKGROUND
    battery == KeepAliveState.NotExempt -> GuardHint.BATTERY
    notification == NoticePermissionState.Denied -> GuardHint.NOTICE
    else -> null
}

object KeepAlive {
    internal fun standby(context: Context): StandbyPolicy? {
        if (Build.VERSION.SDK_INT < 33) return null
        val power = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull() ?: return null
        val enabled = runCatching { power.isLowPowerStandbyEnabled }.getOrNull()
        val exempt = if (enabled == true && Build.VERSION.SDK_INT >= 34) {
            runCatching { power.isExemptFromLowPowerStandby }.getOrNull()
        } else null
        return standbyPolicy(enabled, exempt)
    }

    fun backgroundRestricted(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < 28) return null
        return runCatching { context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted }.getOrNull()
    }

    fun openAppSettings(context: Context) = runCatching {
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
    }.isSuccess

    /** 纯函数：null 是读不到，不许当成没放行去吓用户。 */
    fun classify(ignoringBatteryOptimizations: Boolean?): KeepAliveState =
        when (ignoringBatteryOptimizations) {
            true -> KeepAliveState.Exempt
            false -> KeepAliveState.NotExempt
            null -> KeepAliveState.Unknown
        }

    fun read(context: Context): KeepAliveState {
        val power = runCatching {
            context.getSystemService(PowerManager::class.java)
        }.getOrNull() ?: return KeepAliveState.Unknown
        return classify(
            runCatching {
                power.isIgnoringBatteryOptimizations(context.packageName)
            }.getOrNull()
        )
    }

    /**
     * 点行时打开的系统入口：先试针对本应用的放行弹窗，
     * 厂商改了入口打不开时退到电池优化总设置页，不装作点了没反应。
     */
    fun openSettings(context: Context, requestExemption: Boolean = true): Boolean {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
        if (requestExemption && runCatching { context.startActivity(direct) }.isSuccess) {
            return true
        }
        return runCatching {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            )
        }.isSuccess
    }
}
