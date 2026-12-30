package anyfree.tools.wlan

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 全开通道的真流量：libbox 状态订阅给的累计收发字节。查不到就是 null，不编数。 */
data class EngineTraffic(val downBytes: Long, val upBytes: Long)

/** 字节数说人话：123B / 1.2KB / 34.5MB / 1.2GB。负数当 0。 */
fun formatBytes(bytes: Long): String {
    val value = bytes.coerceAtLeast(0)
    return when {
        value >= 1_000_000_000 -> "%.1fGB".format(value / 1e9)
        value >= 1_000_000 -> "%.1fMB".format(value / 1e6)
        value >= 1_000 -> "%.1fKB".format(value / 1e3)
        else -> "${value}B"
    }
}

/** 状态行后缀：没流量或没数据就不占地方。 */
fun trafficSuffix(traffic: EngineTraffic?): String =
    if (traffic == null || (traffic.downBytes <= 0 && traffic.upBytes <= 0)) ""
    else " · ↓${formatBytes(traffic.downBytes)} ↑${formatBytes(traffic.upBytes)}"

/**
 * 今日流量分流：全开时直连和 VPN 各走了多少（下+上），落盘跨重启。
 * 只累加 libbox 连接事件的流量增量（UPDATE/CLOSED 的 delta），
 * 快照里的存量不算、认不出出站的不算，不估算。
 * 直连模式只有 DNS 进通道、WireGuard 单独引擎没有分流，都不记，
 * 界面就只在全开记过数时显示。
 */
data class TrafficSplitState(
    val dayKey: String = "",
    val directToday: Long = 0,
    val vpnToday: Long = 0
)

/** 跨天归零。纯函数，方便单测。 */
fun trafficSplitCurrent(state: TrafficSplitState, todayKey: String): TrafficSplitState =
    if (state.dayKey == todayKey) state
    else TrafficSplitState(dayKey = todayKey)

/** 记一笔增量；动作不是直连/VPN 或字节不正，原样返回。纯函数。 */
fun trafficSplitRecorded(
    state: TrafficSplitState,
    todayKey: String,
    action: String,
    bytes: Long
): TrafficSplitState = when {
    bytes <= 0 -> state
    action == "直连" -> trafficSplitRecordedBatch(state, todayKey, bytes, 0)
    action == "VPN" -> trafficSplitRecordedBatch(state, todayKey, 0, bytes)
    else -> state
}

/**
 * 一批增量一次记：全开一次回调几十条连接事件，原先逐条进锁、
 * 逐条发状态流。现调用方先按边汇总，整批只记一次；
 * 两边都不正原样返回（不顺手跨天归零，口径与逐条一致）。纯函数。
 */
fun trafficSplitRecordedBatch(
    state: TrafficSplitState,
    todayKey: String,
    directBytes: Long,
    vpnBytes: Long
): TrafficSplitState {
    val direct = directBytes.coerceAtLeast(0)
    val vpn = vpnBytes.coerceAtLeast(0)
    if (direct == 0L && vpn == 0L) return state
    val current = trafficSplitCurrent(state, todayKey)
    return current.copy(
        directToday = current.directToday + direct,
        vpnToday = current.vpnToday + vpn
    )
}

/** 界面一行话：哪边没流量就不提哪边，都没有就不占地方。 */
fun trafficSplitLabel(state: TrafficSplitState, todayKey: String): String {
    val current = trafficSplitCurrent(state, todayKey)
    val parts = mutableListOf<String>()
    if (current.directToday > 0) parts += "直连 ${formatBytes(current.directToday)}"
    if (current.vpnToday > 0) parts += "VPN ${formatBytes(current.vpnToday)}"
    return if (parts.isEmpty()) "" else "今日" + parts.joinToString(" · ")
}

object TrafficSplitStats {
    private val _state = MutableStateFlow(TrafficSplitState())
    val state: StateFlow<TrafficSplitState> = _state.asStateFlow()

    @Volatile
    private var loaded = false

    @Volatile
    private var appContext: Context? = null

    private val persister = ThrottledPersister { commit ->
        val context = appContext ?: return@ThrottledPersister
        synchronized(this) {
            val state = _state.value
            val editor = prefs(context).edit()
                .putString("split_day", state.dayKey)
                .putLong("split_direct_today", state.directToday)
                .putLong("split_vpn_today", state.vpnToday)
            if (commit) editor.commit() else editor.apply()
        }
    }

    @Synchronized
    fun ensureLoaded(context: Context) {
        appContext = context.applicationContext
        if (loaded) return
        val prefs = prefs(context)
        _state.value = TrafficSplitState(
            dayKey = prefs.getString("split_day", "").orEmpty(),
            directToday = prefs.getLong("split_direct_today", 0),
            vpnToday = prefs.getLong("split_vpn_today", 0)
        )
        loaded = true
    }

    @Synchronized
    fun record(context: Context, action: String, bytes: Long) {
        if (bytes <= 0) return
        when (action) {
            "直连" -> recordBatch(context, bytes, 0)
            "VPN" -> recordBatch(context, 0, bytes)
        }
    }

    /** 一批连接事件汇总后一次记，整批只发一次状态流、只判一次落盘节流。 */
    @Synchronized
    fun recordBatch(context: Context, directBytes: Long, vpnBytes: Long) {
        if (directBytes <= 0 && vpnBytes <= 0) return
        ensureLoaded(context)
        val before = _state.value
        val after = trafficSplitRecordedBatch(
            before, BlockStats.todayKey(), directBytes, vpnBytes
        )
        if (after == before) return
        _state.value = after
        // 连接事件一秒可能几十条，落盘节流到 3 秒一次；跨天立即写。
        // 节流内的最后一批有尾随落盘兜底（见 ThrottledPersister），
        // 不然停用后没新事件，那一批流量永远只在内存里。
        persister.markDirty(force = after.dayKey != before.dayKey)
    }

    private fun prefs(context: Context) =
        context.applicationContext
            .getSharedPreferences("anyfree", Context.MODE_PRIVATE)
}
