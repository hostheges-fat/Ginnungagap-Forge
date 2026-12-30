package anyfree.tools.wlan

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 磁贴长什么样，纯函数方便单测。副标题只报真状态，不写口号。 */
data class TilePresentation(val active: Boolean, val subtitle: String)

fun tilePresentation(
    singBox: EngineStatus,
    singBoxName: String,
    wireGuard: EngineStatus,
    wireGuardName: String,
    local: EngineStatus,
    deciding: Boolean = false,
    fallback: Boolean = singBox == EngineStatus.FAILED
): TilePresentation = when {
    singBox == EngineStatus.RUNNING ->
        TilePresentation(true, if (singBoxName.isBlank()) "智能分流" else "分流 · $singBoxName")
    wireGuard == EngineStatus.RUNNING ->
        TilePresentation(true, if (wireGuardName.isBlank()) "VPN" else "VPN · $wireGuardName")
    local == EngineStatus.RUNNING && fallback ->
        TilePresentation(true, "已退回直连")
    local == EngineStatus.RUNNING ->
        TilePresentation(true, "仅用直连")
    singBox == EngineStatus.STARTING || wireGuard == EngineStatus.STARTING ||
        local == EngineStatus.STARTING || deciding ->
        TilePresentation(true, "开启中")
    singBox == EngineStatus.FAILED || wireGuard == EngineStatus.FAILED ||
        local == EngineStatus.FAILED ->
        TilePresentation(false, "开启失败")
    else -> TilePresentation(false, "未开启")
}

/**
 * 磁贴请 MainActivity 接着开优化的一次性凭据，只活在本进程内存里。
 * MainActivity 是桌面入口必须对外导出，Intent 标记谁都能伪造：别的 app
 * 显式发 Intent 带上标记，已授权时就能替用户把通道打开。凭据不进 Intent，
 * 外部伪造不了；进程在打开 app 前被杀就失效，用户自己点一次，不误开。
 * 带时限：磁贴点了却没打开 app，过期作废，下次手动进 app 不会突然自开。
 */
object OptimizeLaunch {
    private const val VALID_MS = 30_000L
    @Volatile private var requestedAt = 0L

    fun request(nowMs: Long = System.currentTimeMillis()) {
        requestedAt = nowMs
    }

    fun consume(nowMs: Long = System.currentTimeMillis()): Boolean {
        val at = requestedAt
        requestedAt = 0L
        return at != 0L && nowMs - at in 0..VALID_MS
    }
}

/** 任一引擎在跑或正在开，磁贴点下去就是关。 */
fun anyEngineActive(vararg statuses: EngineStatus): Boolean =
    statuses.any { it == EngineStatus.RUNNING || it == EngineStatus.STARTING }

/**
 * 下拉快捷开关：不用进 app，一点开/关一键优化，状态直接看副标题。
 * 已授权时点完不打开 app；没授权才打开 app 走系统授权，授权完自动开。
 * 被动磁贴：下拉打开时才绑定刷新，不常驻进程耗电；
 * 下拉开着期间订阅引擎状态，开启中→运行中当场变。
 */
class OptimizeTileService : TileService() {

    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
        scope?.cancel()
        val listening = CoroutineScope(Dispatchers.Main + Job())
        scope = listening
        val flows: List<StateFlow<*>> = listOf(
            SingBoxEngine.status, SingBoxEngine.runningName,
            WireGuardEngine.status, WireGuardEngine.runningName,
            TunnelState.status, AutoOptimize.deciding, EnginePrefs.fallbackState(this)
        )
        flows.forEach { flow ->
            listening.launch { flow.collect { updateTile() } }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        // 锁屏时先解锁再动通道，免得口袋里误触把网络关了
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    private fun toggle() {
        // 还在后台决定走哪条也算开着：点下去取消这次决定，
        // 不然决定回来又自己开起来
        val active = AutoOptimize.deciding.value || anyEngineActive(
            SingBoxEngine.status.value,
            WireGuardEngine.status.value,
            TunnelState.status.value
        )
        when {
            active -> AutoOptimize.stopAll(this)
            VpnService.prepare(this) == null -> AutoOptimize.start(this)
            else -> openAppForAuthorization()
        }
        updateTile()
    }

    private fun openAppForAuthorization() {
        OptimizeLaunch.request()
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val presentation = tilePresentation(
            singBox = SingBoxEngine.status.value,
            singBoxName = SingBoxEngine.runningName.value,
            wireGuard = WireGuardEngine.status.value,
            wireGuardName = WireGuardEngine.runningName.value,
            local = TunnelState.status.value,
            deciding = AutoOptimize.deciding.value,
            fallback = EnginePrefs.inFallback(this)
        )
        tile.label = "AnyFREE"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_optimize)
        tile.state = if (presentation.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = presentation.subtitle
        }
        tile.contentDescription = "AnyFREE，${presentation.subtitle}"
        tile.updateTile()
    }
}
