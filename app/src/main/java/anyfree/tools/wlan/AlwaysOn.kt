package anyfree.tools.wlan

import android.app.Service
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

/**
 * 系统「常开 VPN / 断开连接时阻止」。
 *
 * 本 app 有两条自己的 VpnService（本地通道、全开），系统常开时
 * 拉起哪一条不由我们定，拉起的意图也不带我们自己的标记。
 * 被系统拉起的那条不能闷头自己跑：上次是全开却只起本地 DNS 通道，
 * 国际流量就悄悄直连了，恢复记录还会被改成本地。
 * 所以系统拉起一律转交：按上次的引擎恢复；没有记录就按一键优化
 * 自动选（有配置全开、没配置直连，尊重「不用 VPN」）。
 *
 * 锁定（断网防泄漏）只有全开的整机 TUN 扛得住：本地通道只路由
 * DNS 一个地址，锁定下其余流量会被系统挡死。本地通道起来后
 * 发现锁定开着且能全开，就切全开，不留一个假在线。
 */
enum class SystemStartAction {
    /** 就是该跑的通道，照常起。 */
    RUN_SELF,

    /** 按上次的引擎恢复（全开顺带重新生成配置，不用旧的）。 */
    RESTORE_LAST,

    /** 没记录：按一键优化自动选。 */
    AUTO_OPTIMIZE
}

internal fun canResumeService(sticky: Boolean, last: LastEngine, authorized: Boolean): Boolean =
    authorized && (!sticky || last != LastEngine.NONE)

/** 纯函数：被系统拉起的是 [self]，上次跑的是 [last]，该怎么办。 */
fun systemStartAction(last: LastEngine, self: LastEngine): SystemStartAction =
    when {
        last == LastEngine.NONE -> SystemStartAction.AUTO_OPTIMIZE
        // 全开被系统拉起时手里没有配置名、磁盘上可能是旧配置，
        // 走恢复重新生成，不拿旧配置硬起
        last == self && self == LastEngine.LOCAL -> SystemStartAction.RUN_SELF
        else -> SystemStartAction.RESTORE_LAST
    }

internal class VpnHandoff(private val service: VpnService) {
    private var waiting: Job? = null
    private var latestStart = 0

    fun cancel() {
        waiting?.cancel()
        waiting = null
    }

    fun systemStart(self: LastEngine, sticky: Boolean, startId: Int, promote: () -> Unit): Int? {
        latestStart = startId
        if (waiting?.isActive == true) return Service.START_STICKY
        val app = service.applicationContext
        val last = EnginePrefs.lastEngine(app)
        val statuses = listOf(TunnelState.status.value, WireGuardEngine.status.value, SingBoxEngine.status.value)
        val starting = AutoOptimize.deciding.value || EngineStatus.STARTING in statuses
        if (EngineStatus.RUNNING in statuses || !canResumeService(sticky, last, vpnAuthorized(app))) {
            service.stopSelf(startId)
            return Service.START_NOT_STICKY
        }
        val action = systemStartAction(restoreTarget(last, EnginePrefs.vpnDisabled(app), EnginePrefs.inFallback(app)), self)
        if (!starting && action == SystemStartAction.RUN_SELF) return null
        if (runCatching { promote() }.isFailure) {
            service.stopSelf(startId)
            return Service.START_NOT_STICKY
        }
        if (AutoOptimize.deciding.value) {
            EngineRestore.restoreOrSelect(app)
        } else if (!starting) {
            if (action == SystemStartAction.AUTO_OPTIMIZE) AutoOptimize.start(app)
            else EngineRestore.restoreOrSelect(app)
        }
        waiting = CoroutineScope(Dispatchers.Main).launch {
            withTimeoutOrNull(15_000L) { channelStarting().first { !it } }
            service.stopSelfResult(latestStart)
        }
        return Service.START_STICKY
    }
}

/** 系统常开/锁定状态。只有通道真跑起来后系统才给真答案，没跑就是 null，不猜。 */
data class AlwaysOnInfo(
    val engine: LastEngine,
    val alwaysOn: Boolean,
    val lockdown: Boolean
)

object AlwaysOnState {
    private val _info = MutableStateFlow<AlwaysOnInfo?>(null)
    val info: StateFlow<AlwaysOnInfo?> = _info.asStateFlow()
    private val live = MutableStateFlow<LiveTunnel?>(null)
    internal val session = live.asStateFlow()
    private var owner: WeakReference<VpnService>? = null
    private var activeEngine = LastEngine.NONE

    /** 通道建立后调用。安卓 10 以下没有这个接口，保持未知。 */
    @Synchronized
    fun update(service: VpnService, engine: LastEngine) {
        if (owner?.get() !== service || activeEngine != engine) {
            live.value = LiveTunnel(engine, SystemClock.elapsedRealtime())
        }
        owner = WeakReference(service)
        activeEngine = engine
        refresh()
    }

    @Synchronized
    fun refresh() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val service = owner?.get()
        _info.value = if (service == null) null else runCatching {
            AlwaysOnInfo(
                engine = activeEngine,
                alwaysOn = service.isAlwaysOn,
                lockdown = service.isLockdownEnabled
            )
        }.getOrNull()
    }

    /** 只清自己那条的，免得转交时旧通道把新通道的状态清掉。 */
    @Synchronized
    fun clearIf(service: VpnService) {
        if (owner?.get() !== service) return
        owner = null
        live.value = null
        activeEngine = LastEngine.NONE
        _info.value = null
    }

    fun isLockdown(engine: LastEngine): Boolean =
        _info.value?.let { it.engine == engine && it.lockdown } == true
}

/** 界面一行字：没测到就不写，不把未知说成未开。纯函数。 */
fun alwaysOnLabel(info: AlwaysOnInfo?): String = when {
    info == null -> ""
    info.lockdown -> "已开"
    info.alwaysOn -> "常开，未锁定"
    else -> "未开"
}
