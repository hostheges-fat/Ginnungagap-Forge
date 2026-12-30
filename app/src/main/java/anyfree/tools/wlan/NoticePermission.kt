package anyfree.tools.wlan

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

/**
 * 通道通知能不能看见。
 *
 * 清单里声明了 POST_NOTIFICATIONS，但安卓 13+ 还要运行时申请，
 * 以前从没申请过：新装默认拒绝，通道的前台服务通知（状态 +
 * 「关闭」按钮）就不进通知栏，看状态、关通道都得进 app，
 * 正是用户嫌官方 VPN 软件的毛病。
 *
 * 问的时机：通道真开起来那一刻问一次（不冷启动打扰，
 * 也不和 VPN 系统授权框叠在一起）。拒绝了不反复弹，
 * 连接页露一行「通知 未开」给回头路，放行后自动消失。
 */
sealed interface NoticePermissionState {
    /** 能看见：已放行，或安卓 12 以下不需要申请。 */
    data object Granted : NoticePermissionState

    /** 没放行，通道通知进不了通知栏。 */
    data object Denied : NoticePermissionState

    /** 读不到，不猜。 */
    data object Unknown : NoticePermissionState
}

object NoticePermission {

    private const val PREFS = "anyfree"
    private const val KEY_ASKED = "notice_permission_asked"
    private const val REQUEST_CODE = 1002

    /** 纯函数：安卓 13 以下通知默认能发，不用问；读不到不当拒绝。 */
    fun classify(sdkInt: Int, granted: Boolean?): NoticePermissionState = when {
        sdkInt < 33 -> NoticePermissionState.Granted
        granted == true -> NoticePermissionState.Granted
        granted == false -> NoticePermissionState.Denied
        else -> NoticePermissionState.Unknown
    }

    /** 只问一次：问过就不再弹，剩下交给连接页那一行。 */
    fun shouldAsk(sdkInt: Int, granted: Boolean?, askedBefore: Boolean): Boolean =
        classify(sdkInt, granted) == NoticePermissionState.Denied && !askedBefore

    internal fun visibility(permission: NoticePermissionState, appEnabled: Boolean?, channelEnabled: Boolean?) = when {
        appEnabled == false || channelEnabled == false -> NoticePermissionState.Denied
        appEnabled == null && permission == NoticePermissionState.Granted -> NoticePermissionState.Unknown
        else -> permission
    }

    private fun liveChannel() = when (AlwaysOnState.session.value?.engine) {
        LastEngine.SINGBOX -> SingBoxVpnService.CHANNEL_ID
        LastEngine.LOCAL -> LocalVpnService.CHANNEL_ID
        else -> null
    }

    fun read(context: Context): NoticePermissionState {
        val granted = runCatching {
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        }.getOrNull()
        val manager = context.getSystemService(NotificationManager::class.java)
        val enabled = runCatching { manager?.areNotificationsEnabled() }.getOrNull()
        val importance = runCatching { liveChannel()?.let { manager?.getNotificationChannel(it)?.importance } }.getOrNull()
        return visibility(classify(Build.VERSION.SDK_INT, granted), enabled, importance?.let { it != NotificationManager.IMPORTANCE_NONE })
    }

    fun askedBefore(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ASKED, false)

    /**
     * 通道开起来后调用：没问过才弹系统申请框，不挡开启本身。
     * 先记「问过」再弹，免得拒绝后每次开通道都弹一遍。
     */
    fun askIfNeeded(context: Context) {
        val activity = context as? Activity ?: return
        val granted = runCatching {
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrNull()
        if (!shouldAsk(Build.VERSION.SDK_INT, granted, askedBefore(activity))) return
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ASKED, true).apply()
        runCatching {
            activity.requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_CODE
            )
        }
    }

    /** 连接页「通知 未开」点开的系统入口：本应用的通知设置页。 */
    fun openSettings(context: Context): Boolean {
        val channel = liveChannel()
        if (channel != null && runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager?.areNotificationsEnabled() != true ||
                manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE) return@runCatching false
            context.startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, channel))
            true
        }.getOrDefault(false)) return true
        return runCatching {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }.isSuccess
    }
}
