package anyfree.tools.wlan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive

internal data class WifiReading(
    val wifi: WifiState,
    val probe: LatencyProbe? = null,
    val interference: Double? = null,
    val measuredAt: Long? = null
) {
    val assessment = WifiScore.assess(wifi.connected, wifi.rssi, wifi.linkSpeedMbps, wifi.band,
        probe?.medianMs, probe?.jitterMs, probe?.lossPercent, interference)

    fun update(current: WifiState, now: Long): WifiReading {
        val expired = measuredAt != null && now - measuredAt >=
            HomeProbeSchedule.PROBE_INTERVAL_MS + 3 * HomeProbeSchedule.WIFI_POLL_MS
        return if (expired || !current.connected || HomeProbeSchedule.networkKey(current) != HomeProbeSchedule.networkKey(wifi)) {
            WifiReading(current)
        } else copy(wifi = current)
    }
}

internal class WifiMonitor(private val app: Context) {
    private var latest = WifiReading(WifiState())

    fun watchRadio(changed: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!isInitialStickyBroadcast && intent.action == WifiManager.WIFI_STATE_CHANGED_ACTION) changed()
            }
        }
        val listening = runCatching {
            ContextCompat.registerReceiver(app, receiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        return { if (listening) runCatching { app.unregisterReceiver(receiver) } }
    }

    fun readings(canProbe: () -> Boolean = { true }) = flow {
        val session = currentCoroutineContext()
        while (session.isActive) {
            val current = readWifiState(app)
            val now = SystemClock.elapsedRealtime()
            latest = latest.update(current, now)
            emit(latest)
            if (canProbe() && current.connected && current.access != WifiAccess.SIGN_IN && HomeProbeSchedule.shouldProbe(now, latest.measuredAt, false)) {
                val probe = measureLatencyProbe(app, current) { session.isActive && canProbe() }
                session.ensureActive()
                if (!canProbe()) continue
                val interference = readCachedInterferenceDb(app, current)
                val after = readWifiState(app)
                if (HomeProbeSchedule.networkKey(current) != HomeProbeSchedule.networkKey(after)) continue
                if (probe != null) {
                    latest = WifiReading(after, probe, interference, SystemClock.elapsedRealtime())
                    latest.assessment.score?.let { ScoreHistory.record(app, it) }
                    emit(latest)
                }
            }
            delay(HomeProbeSchedule.WIFI_POLL_MS)
        }
    }.flowOn(Dispatchers.IO)
}
