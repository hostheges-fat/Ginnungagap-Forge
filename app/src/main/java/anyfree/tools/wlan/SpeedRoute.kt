package anyfree.tools.wlan

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL

internal data class SpeedRoute(
    val label: String,
    val metered: Boolean,
    val current: () -> Boolean,
    val probe: () -> Int?,
    val open: (URL) -> HttpURLConnection
)

internal fun <T> speedCandidate(
    wifi: WifiState,
    candidates: List<UnderlyingCandidate<T>>,
    handle: (T) -> Long
): UnderlyingCandidate<T>? {
    val validated = candidates.filter { it.isValidated }
    if (!wifi.connected) return pickUnderlying(validated)
    if (wifi.access != WifiAccess.VALIDATED) return null
    return validated.firstOrNull { it.isWifiOrEthernet && handle(it.value) == wifi.networkHandle }
}

internal fun speedRoute(context: Context, wifi: WifiState): SpeedRoute? {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val expected = HomeProbeSchedule.networkKey(wifi)
    fun candidate() = speedCandidate(wifi, underlyingCandidates(manager)) { it.networkHandle }
    val selected = candidate() ?: return null
    val network = selected.value
    val caps = manager.getNetworkCapabilities(network) ?: return null
    val label = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
        else -> "其他网络"
    }
    return SpeedRoute(
        label = label,
        metered = !selected.isNotMetered,
        current = {
            val now = candidate()
            now?.value == network && now.isNotMetered == selected.isNotMetered &&
                HomeProbeSchedule.networkKey(readWifiState(context)) == expected
        },
        probe = network::tcpLatencyMs,
        open = { url -> network.openConnection(url) as HttpURLConnection }
    )
}
