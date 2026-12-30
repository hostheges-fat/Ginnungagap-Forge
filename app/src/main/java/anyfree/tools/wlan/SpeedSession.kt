package anyfree.tools.wlan

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class SpeedPhase { Idle, Running, Finished, Stopped }

internal data class LoadLatency(val medianMs: Int?, val replies: Int, val attempts: Int) {
    fun changeFrom(idle: LoadLatency?): Int? {
        val baseline = idle?.medianMs ?: return null
        return medianMs?.minus(baseline)
    }
}

internal fun loadLatency(samples: List<Int?>): LoadLatency {
    val replies = samples.count { it != null }
    val enough = replies >= 3 && replies * 2 > samples.size
    return LoadLatency(if (enough) WifiScore.probeStats(samples).medianMs else null, replies, samples.size)
}

internal class LoadWindow {
    private var latest = mutableListOf<Int?>()
    @Volatile private var active: MutableList<Int?>? = null

    fun loading(started: Boolean) {
        if (started) latest = mutableListOf()
        active = if (started) latest else null
    }

    fun sample(probe: () -> Int?): Boolean {
        val window = active ?: return false
        val latency = probe()
        if (active === window) window.add(latency)
        return true
    }

    fun result() = loadLatency(latest)
}

internal data class SpeedReading(
    val phase: SpeedPhase = SpeedPhase.Idle,
    val mbps: Double? = null,
    val source: String? = null,
    val bytes: Long = 0,
    val latency: LoadLatency? = null
)

internal data class SpeedSnapshot(
    val download: SpeedReading = SpeedReading(),
    val upload: SpeedReading = SpeedReading(),
    val idle: LoadLatency? = null,
    val route: String = "",
    val notice: String = "",
    val running: Boolean = false
)

internal class SpeedSession(
    private val resolve: () -> SpeedRoute?,
    private val download: (SpeedTransfer) -> SpeedTest.Result? = SpeedTransfer::download,
    private val upload: (SpeedTransfer) -> SpeedTest.Result? = SpeedTransfer::upload
) {
    private val latest = MutableStateFlow(SpeedSnapshot())
    val state = latest.asStateFlow()
    private var stopRequested: AtomicBoolean? = null

    fun stop() {
        stopRequested?.set(true)
    }

    fun toggle(scope: CoroutineScope) {
        if (stopRequested != null) return stop()
        val stop = AtomicBoolean()
        stopRequested = stop
        latest.value = SpeedSnapshot(running = true)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) { runTest(stop) }
            } finally {
                latest.value = latest.value.copy(running = false)
                stopRequested = null
            }
        }
    }

    private suspend fun runTest(stop: AtomicBoolean) = coroutineScope {
        val route = runCatching(resolve).getOrNull()
        if (route == null) {
            latest.value = SpeedSnapshot(notice = "没有已验证的网络")
            return@coroutineScope
        }
        val changed = AtomicBoolean()
        fun checkRoute(): Boolean {
            if (!runCatching(route.current).getOrDefault(false)) changed.set(true)
            return !changed.get()
        }
        fun keepGoing() = isActive && !stop.get() && !changed.get()
        val guard = launch {
            while (keepGoing()) {
                delay(1000)
                if (!checkRoute()) break
            }
        }
        try {
            if (!checkRoute()) return@coroutineScope
            val label = if (route.metered) "${route.label} · 轻量" else route.label
            latest.value = latest.value.copy(route = label)
            val baseline = mutableListOf<Int?>()
            repeat(5) { index ->
                if (index > 0) delay(60)
                if (!keepGoing()) return@coroutineScope
                baseline += route.probe()
            }
            if (!keepGoing() || !checkRoute()) return@coroutineScope
            latest.value = latest.value.copy(idle = loadLatency(baseline))
            measure(route, download, ::keepGoing) { latest.value = latest.value.copy(download = it) }
            if (keepGoing() && checkRoute()) {
                measure(route, upload, ::keepGoing) { latest.value = latest.value.copy(upload = it) }
            }
        } finally {
            guard.cancelAndJoin()
            if (!checkRoute()) latest.value = SpeedSnapshot(notice = "网络已变化，请重新测速")
            else if (stop.get() && latest.value.idle == null) latest.value = SpeedSnapshot(notice = "已停止")
        }
    }

    private suspend fun measure(
        route: SpeedRoute,
        run: (SpeedTransfer) -> SpeedTest.Result?,
        keepGoing: () -> Boolean,
        publish: (SpeedReading) -> Unit
    ) = coroutineScope {
        publish(SpeedReading(SpeedPhase.Running))
        val window = LoadWindow()
        val sampler = launch {
            while (isActive && keepGoing()) {
                delay(if (window.sample(route.probe)) 200L else 50L)
            }
        }
        val transfer = SpeedTransfer(route, keepGoing, { speed ->
            if (keepGoing()) publish(SpeedReading(SpeedPhase.Running, speed))
        }, window::loading)
        val result = try {
            run(transfer)
        } finally {
            sampler.cancelAndJoin()
        }
        val phase = if (keepGoing()) SpeedPhase.Finished else SpeedPhase.Stopped
        publish(SpeedReading(phase, result?.mbps, result?.source, transfer.transferred,
            if (result != null && phase == SpeedPhase.Finished) window.result() else null))
    }
}
