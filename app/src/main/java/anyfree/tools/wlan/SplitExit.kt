package anyfree.tools.wlan

internal enum class ExitPhase(val title: String, val detail: String) {
    CHECKING("正在验证分流", "本地通道已开 · 等待出口回复"),
    RETRYING("正在复测出口", "首次未收到 HTTPS 回复"),
    DNS_STALLED("VPN DNS 未响应", "正在寻找其他可用出口"),
    TRAFFIC_STALLED("VPN 网页无下行", "多个目标未回复 · 正在复查出口"),
    VERIFIED("分流运行中", "内地直连 · 国际出口已验证"),
    IDLE("分流待复测", "下次使用国际出口时重新验证"),
    STANDBY("待机中", "系统允许联网后继续验证出口"),
    NO_REPLY("出口未验证", "请复测或更换节点"),
    OFFLINE("等待网络", "网络恢复后重新验证"),
    DISCONNECTED("等待内核状态", "正在恢复出口检测");

    val stalled: Boolean get() = this == DNS_STALLED || this == TRAFFIC_STALLED
}

internal data class SplitExit(
    val phase: ExitPhase = ExitPhase.CHECKING,
    val delays: Map<String, Int> = emptyMap(),
    val activeFile: String? = null,
    val webReply: Boolean = false,
    val retry: ExitRetry? = null
) {
    val detail: String get() = delays[activeFile]?.let {
        if (webReply) "VPN 网页有下行 · 出口 $it ms" else "国际出口 HTTPS · $it ms"
    } ?: retry?.let { "已安排复测 ${it.attempt}/3 · 可立即复测" } ?: phase.detail
}

internal data class ExitRetry(val attempt: Int, val timer: SplitRetry.Scheduled) {
    fun label(nowMs: Long): String {
        val seconds = (timer.remaining(nowMs) + 999L) / 1_000L
        return when {
            seconds == 0L -> "等待可用网络窗口"
            seconds <= 60L -> "$seconds 秒后复测出口"
            else -> "${(seconds + 59) / 60} 分钟后复测出口"
        }
    }
}

internal fun autoRetestWindow(idleOpen: Boolean, interactive: Boolean, standby: StandbyPolicy?): Boolean =
    idleOpen && (interactive || standby == StandbyPolicy.OFF || standby == StandbyPolicy.EXEMPT)

internal class ExitDispatch(val ticket: ExitRetry, private val path: PhysicalLink, nowSec: Long) {
    val sinceSec = nowSec + 1L

    fun send(pending: ExitRetry?, current: PhysicalLink?, windowOpen: () -> Boolean, request: () -> Unit): Boolean {
        if (ticket !== pending || !path.samePath(current) || current?.canRefreshAfterSleep(path.handle) != true ||
            !windowOpen()) return false
        request()
        return true
    }
}

internal class ExitRecovery(private val record: (RecoveryKind) -> Unit) {
    private val delays = longArrayOf(30_000L, 120_000L, 600_000L)
    private var attempts = 0
    private var failed = false
    private var paused = false
    private var path: PhysicalLink? = null
    @Volatile private var checking = false
    @Volatile private var nextCheckMs = 0L
    @Volatile var pending: ExitRetry? = null
        private set

    fun reset() {
        attempts = 0
        failed = false
        paused = false
        path = null
        cancel()
    }

    private fun cancel() {
        pending = null
        checking = false
        nextCheckMs = 0L
    }

    fun update(phase: ExitPhase, link: PhysicalLink?, nowMs: Long): ExitRetry? {
        if (link == null || !link.samePath(path)) reset()
        path = link
        if (phase == ExitPhase.VERIFIED) {
            if (failed) record(RecoveryKind.EXIT_BACK)
            reset()
        } else if (phase != ExitPhase.NO_REPLY || link?.permitsBackgroundCheck != true) {
            cancel()
        } else if (pending == null) {
            val delay = delays.getOrNull(attempts)
            if (delay != null) {
                pending = ExitRetry(attempts + 1, SplitRetry.Scheduled(nowMs + delay, delay))
                if (!failed) record(RecoveryKind.EXIT_WAIT)
            } else if (!paused) {
                paused = true
                record(RecoveryKind.EXIT_PAUSED)
            }
            failed = true
        }
        return pending
    }

    fun due(nowMs: Long) = pending?.takeIf { !checking && nowMs >= nextCheckMs && nowMs >= it.timer.deadlineMs }

    fun begin(ticket: ExitRetry, nowMs: Long, windowOpen: () -> Boolean): Boolean {
        if (due(nowMs) !== ticket) return false
        if (!windowOpen()) {
            nextCheckMs = nowMs + 30_000L
            return false
        }
        checking = true
        return true
    }

    fun wake() { nextCheckMs = 0L }

    fun claim(ticket: ExitRetry, link: PhysicalLink?, ready: Boolean, nowMs: Long): Boolean {
        if (pending !== ticket || !checking) return false
        checking = false
        val expected = path
        if (!ready || expected == null || link == null || !link.samePath(expected) ||
            !link.canRefreshAfterSleep(expected.handle)) {
            nextCheckMs = nowMs + 30_000L
            return false
        }
        cancel()
        attempts++
        record(RecoveryKind.EXIT_RETEST)
        return true
    }
}

internal data class ExitSample(val tag: String, val timeSec: Long, val delayMs: Int)

private const val EXIT_LIFETIME_SEC = 90L

internal data class ExitSnapshot(val tag: String, val selected: String, val samples: List<ExitSample>) {
    fun decide(count: Int, sinceSec: Long, nowSec: Long): ExitDecision? {
        val single = count == 1 && tag in setOf("wg-out", "ovpn-out") && selected == "peer-0"
        if (count < 1 || (count == 1 && !single)) return null
        val selectedIndex = if (single) 0 else activePoolIndex(tag, selected) ?: return null
        if (!single && selected != "wg-$selectedIndex") return null
        if (selectedIndex !in 0 until count || samples.size != count) return null
        val replies = mutableMapOf<Int, Int>()
        for ((index, sample) in samples.withIndex()) {
            if (sample.tag != (if (single) "peer-0" else "wg-$index")) return null
            if (sample.timeSec > 0 && sample.timeSec >= sinceSec && nowSec - sample.timeSec in 0..EXIT_LIFETIME_SEC &&
                sample.delayMs in 0..15_000) replies[index] = sample.delayMs
        }
        return chooseExit(replies, selectedIndex)
    }

    fun lease(decision: ExitDecision, nowSec: Long, elapsedMs: Long): ExitLease {
        val deadlines = decision.replies.keys.associateWith { index ->
            elapsedMs + (samples[index].timeSec + EXIT_LIFETIME_SEC + 1 - nowSec) * 1000
        }
        return ExitLease(decision.copy(switchTo = null), deadlines)
    }
}

internal data class ExitDecision(val replies: Map<Int, Int>, val active: Int?, val switchTo: Int?)

private fun chooseExit(replies: Map<Int, Int>, selected: Int?): ExitDecision {
    val current = replies[selected]
    val best = replies.minByOrNull { it.value }
    val switch = best?.key?.takeIf { current == null }
    return ExitDecision(replies, selected.takeIf { current != null }, switch)
}

internal class ExitBackoff {
    private val until = mutableMapOf<Int, MutableMap<ExitPhase, Long>>()

    fun clear() = until.clear()

    fun update(index: Int, recovered: Boolean, nowMs: Long, cause: ExitPhase = ExitPhase.DNS_STALLED) {
        require(cause.stalled)
        if (recovered) until[index]?.remove(cause)
        else until.getOrPut(index) { mutableMapOf() }[cause] = nowMs + 60_000L
    }

    fun reason(index: Int): ExitPhase? = until[index]?.keys?.firstOrNull()

    fun route(decision: ExitDecision, nowMs: Long): ExitDecision {
        until.values.forEach { causes -> causes.entries.removeAll { it.value <= nowMs } }
        until.values.removeAll { it.isEmpty() }
        if (until.isEmpty()) return decision
        return chooseExit(decision.replies.filterKeys { it !in until }, decision.active)
    }
}

internal class ExitLease(val decision: ExitDecision, private val deadlines: Map<Int, Long>) {
    val expiresAtMs = deadlines.values.minOrNull() ?: 0L

    fun remaining(elapsedMs: Long): ExitLease? {
        val valid = deadlines.filterValues { it > elapsedMs }
        if (decision.active !in valid) return null
        return ExitLease(decision.copy(replies = decision.replies.filterKeys { it in valid }), valid)
    }
}

internal fun needsExitOnDemand(phase: ExitPhase, ageMs: Long): Boolean =
    phase == ExitPhase.IDLE || (phase == ExitPhase.NO_REPLY && ageMs >= 90_000L) ||
        (phase.stalled && ageMs >= 60_000L)

internal fun needsExitRefresh(asleepMs: Long, ageMs: Long, phase: ExitPhase): Boolean =
    ageMs >= 30_000L && (asleepMs >= LONG_SLEEP_MS || (phase == ExitPhase.NO_REPLY && ageMs >= 90_000L) ||
        (phase.stalled && ageMs >= 60_000L))
