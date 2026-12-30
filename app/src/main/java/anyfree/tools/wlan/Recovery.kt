package anyfree.tools.wlan

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class RecoveryKind(val label: String, val attention: Boolean = false) {
    FALLBACK("已转为临时直连", true),
    LOST_LINK("网络未就绪，暂停回切", true),
    SPLIT_RETRY("正在尝试恢复分流"),
    SPLIT_BACK("智能分流已恢复"),
    PATH_REBOUND("底层网络已切换，正在复测出口"),
    PATH_RESET_FAILED("网络重绑失败，正在复测出口", true),
    STATUS_REPAIR("内核状态中断，正在重连订阅", true),
    STATUS_BACK("内核状态订阅已稳定"),
    EXIT_WAIT("出口未回复，已安排自动复测", true),
    EXIT_RETEST("正在自动复测分流出口"),
    EXIT_BACK("分流出口已重新验证"),
    EXIT_PAUSED("自动复测已用完，等待使用或手动复测", true),
    SPLIT_PAUSED("等待换网或手动重试", true),
    DIRECT_REPAIR("直连中断，安排重连", true),
    DIRECT_BACK("直连已恢复"),
    DIRECT_FAILED("直连未恢复，请检查网络", true)
}

internal data class RecoveryEvent(val kind: RecoveryKind, val timeMs: Long)

internal class RecoveryLog {
    private val events = MutableStateFlow<List<RecoveryEvent>>(emptyList())
    val recent = events.asStateFlow()

    @Synchronized
    fun record(kind: RecoveryKind, timeMs: Long = System.currentTimeMillis()) {
        val previous = events.value
        val newest = previous.firstOrNull()
        if (newest?.kind == kind && timeMs - newest.timeMs in 0..5_000L) return
        events.value = listOf(RecoveryEvent(kind, timeMs)) + previous.take(5)
    }

    @Synchronized
    fun clear() { events.value = emptyList() }
}

internal class TunnelBackoff {
    private var failures = 0
    private var lastFailure: Long? = null

    fun nextDelay(nowMs: Long): Long? {
        if (lastFailure?.let { nowMs - it >= 60_000 } == true) failures = 0
        lastFailure = nowMs
        return when (failures++) {
            0 -> 1_000L
            1 -> 3_000L
            2 -> 10_000L
            else -> null
        }
    }
}

internal fun ownsLocalRecovery(last: LastEngine, authorized: Boolean, starting: Boolean,
    split: EngineStatus, wireGuard: EngineStatus): Boolean =
    last == LastEngine.LOCAL && authorized && !starting && !anyEngineActive(split, wireGuard)

internal fun mayRetrySplit(fallback: Boolean, directOnly: Boolean, validated: Boolean,
    local: EngineStatus, ownsTunnel: Boolean): Boolean =
    fallback && !directOnly && validated && local == EngineStatus.RUNNING && ownsTunnel

internal sealed interface SplitRetry {
    data object Waiting : SplitRetry
    data object NoRoute : SplitRetry
    data object Paused : SplitRetry
    data class Scheduled(val deadlineMs: Long, val delayMs: Long) : SplitRetry {
        fun remaining(nowMs: Long) = (deadlineMs - nowMs).coerceIn(0L, delayMs)

        fun progress(nowMs: Long) = 1f - remaining(nowMs).toFloat() / delayMs.coerceAtLeast(1L)

        fun nextTick(nowMs: Long): Long {
            val remaining = remaining(nowMs)
            if (remaining <= 0L) return 0L
            val step = if (remaining > 60_000L) 60_000L else 1_000L
            return (remaining - 1L) % step + 1L
        }
    }

    fun label(nowMs: Long): String = when (this) {
        Waiting -> "等待网络恢复"
        NoRoute -> "请先添加线路"
        Paused -> "换网后再试分流"
        is Scheduled -> {
            val seconds = (remaining(nowMs) + 999L) / 1000L
            when {
                seconds <= 0L -> "正在重试分流"
                seconds <= 60L -> "$seconds 秒后重试分流"
                else -> "${(seconds + 59L) / 60L} 分钟后重试分流"
            }
        }
    }
}

internal class RouteRecovery {
    private var lastRequest: Long? = null
    private var stableAttempts = 0
    private var connectedAt: Long? = null

    fun reset() {
        lastRequest = null
        stableAttempts = 0
        connectedAt = null
    }

    fun connected(nowMs: Long) {
        if (connectedAt == null) connectedAt = nowMs
    }

    fun fallbackDelay(nowMs: Long): Long? {
        if (connectedAt?.let { nowMs - it >= 60_000L } == true) reset()
        connectedAt = null
        return when (stableAttempts) {
            0 -> 30_000L
            1 -> 120_000L
            2 -> 600_000L
            else -> null
        }
    }

    fun remaining(nowMs: Long): Long = lastRequest?.let { (30_000L - (nowMs - it)).coerceAtLeast(0L) } ?: 0L

    fun claim(nowMs: Long, fallback: Boolean, directOnly: Boolean, ready: Boolean, stable: Boolean = false): Boolean {
        if (!fallback || directOnly || !ready) return false
        if (remaining(nowMs) > 0) return false
        if (stable && stableAttempts >= 3) return false
        stableAttempts = if (stable) stableAttempts + 1 else 0
        connectedAt = null
        lastRequest = nowMs
        return true
    }
}

internal fun shouldRecoverSplitStop(last: LastEngine, status: EngineStatus, directOnly: Boolean): Boolean =
    last == LastEngine.SINGBOX && status == EngineStatus.RUNNING && !directOnly
