package anyfree.tools.wlan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import java.net.InetSocketAddress
import java.net.Socket

enum class WifiAccess { UNKNOWN, VALIDATED, SIGN_IN, UNVERIFIED }

internal fun wifiAccess(validated: Boolean, portal: Boolean) = when {
    portal -> WifiAccess.SIGN_IN
    validated -> WifiAccess.VALIDATED
    else -> WifiAccess.UNVERIFIED
}

internal fun NetworkCapabilities.wifiAccess() = wifiAccess(
    hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
    hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
)

data class WifiState(
    val connected: Boolean = false,
    val ssid: String = "",
    val bssid: String = "",
    val rssi: Int = 0,
    val linkSpeedMbps: Int = 0,
    val frequencyMhz: Int = 0,
    val ip: String = "",
    val networkHandle: Long? = null,
    val access: WifiAccess = WifiAccess.UNKNOWN,
    val disabled: Boolean = false,
    val enabling: Boolean = false
) {
    val channel: Int get() = channelOf(frequencyMhz)
    val band: String get() = bandOf(frequencyMhz)
}

fun readWifiState(context: Context): WifiState {
    val manager = runCatching { context.applicationContext.getSystemService(WifiManager::class.java) }.getOrNull()
    when (runCatching { manager?.wifiState }.getOrNull()) {
        WifiManager.WIFI_STATE_DISABLED -> return WifiState(disabled = true)
        WifiManager.WIFI_STATE_ENABLING -> return WifiState(enabling = true)
        WifiManager.WIFI_STATE_DISABLING -> return WifiState()
    }
    @Suppress("DEPRECATION")
    val info = runCatching { manager?.connectionInfo }.getOrNull()
    val link = wifiProbeLink(context)
    val handle = link?.network?.networkHandle
    val access = link?.access ?: WifiAccess.UNKNOWN
    val connected = (info?.networkId ?: -1) >= 0 || handle != null
    if (info == null || !connected) return WifiState(connected = connected, networkHandle = handle, access = access)
    val ssid = info.ssid?.trim('"').orEmpty()
    val ipInt = info.ipAddress
    val ip = if (ipInt == 0) "" else listOf(
        ipInt and 0xff, ipInt shr 8 and 0xff, ipInt shr 16 and 0xff, ipInt shr 24 and 0xff
    ).joinToString(".")
    return WifiState(
        connected = connected,
        ssid = ssid.takeUnless { it == "<unknown ssid>" }.orEmpty(),
        bssid = info.bssid.orEmpty(),
        rssi = info.rssi,
        linkSpeedMbps = info.linkSpeed.coerceAtLeast(0),
        frequencyMhz = info.frequency,
        ip = ip,
        networkHandle = handle,
        access = access
    )
}

/** 一张网能不能当探针的路：纯数据方便单测挑网逻辑。 */
internal data class ProbeNetworkCandidate<T>(
    val value: T,
    val isWifi: Boolean,
    val isVpn: Boolean,
    val hasInternet: Boolean,
    val isValidated: Boolean,
    val isNotMetered: Boolean
)

/**
 * 探针只绑 WiFi 网，哪怕它没验证连通。WiFi 连着但宽带断了/
 * 要登录时系统实际走流量，不绑的话探针测的是流量延迟，
 * 评分把 WiFi 信号和流量延迟拼一起报「状态很好」，家里网
 * 明明断了还看不出来。绑上测出全失败才是真话。没有 WiFi 网
 * 返回 null。
 * 多张 WiFi（双频并发）优先已验证、再优先不计费。纯函数。
 */
internal fun <T> pickWifiProbeNetwork(
    candidates: List<ProbeNetworkCandidate<T>>
): T? = candidates
    .filter { it.isWifi && !it.isVpn && it.hasInternet }
    .sortedWith(
        compareByDescending<ProbeNetworkCandidate<T>> { it.isValidated }
            .thenByDescending { it.isNotMetered }
    )
    .firstOrNull()?.value

private data class WifiLink(val network: Network, val access: WifiAccess)

private fun wifiProbeLink(context: Context): WifiLink? {
    val candidates = runCatching {
        val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return null
        connectivity.allNetworks.mapNotNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network)
                ?: return@mapNotNull null
            ProbeNetworkCandidate(
                value = WifiLink(network, capabilities.wifiAccess()),
                isWifi = capabilities.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI
                ),
                isVpn = capabilities.hasTransport(
                    NetworkCapabilities.TRANSPORT_VPN
                ),
                hasInternet = capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET
                ),
                isValidated = capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED
                ),
                isNotMetered = capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                )
            )
        }
    }.getOrDefault(emptyList())
    return pickWifiProbeNetwork(candidates)
}

/**
 * 延迟探针：连 8 次公共 DNS 的 53 端口，算中位延迟/抖动/失败率。
 * TCP 建连耗时约等于一个往返加对端应答，不是 ICMP 往返，
 * 只当端到端通畅程度的代理指标用，公式锚点也按这个口径定（见 WifiScore）。
 * 阻塞调用，放 IO 线程；全失败时 medianMs 为 null、失败率 100，不编数字。
 *
 * 有 WiFi 网就把 socket 绑到它上面测（见 pickWifiProbeNetwork）；
 * 本 app 在三条通道里都被排除在隧道外，探针本来就不绕 VPN，
 * 延迟高是 WiFi/宽带的事，不许错怪节点。
 */
internal fun measureLatencyProbe(
    context: Context,
    expectedWifi: WifiState,
    attempts: Int = 8,
    shouldContinue: () -> Boolean = { true }
): LatencyProbe? {
    val wifiNetwork = wifiProbeLink(context)?.network ?: return null
    if (!HomeProbeSchedule.probeMatches(expectedWifi, wifiNetwork.networkHandle)) return null
    val samples = ArrayList<Int?>(attempts)
    repeat(attempts) { index ->
        // 切页/进后台后别把剩下几次也打完，当前这次超时封顶 600ms
        if (!shouldContinue()) return WifiScore.probeStats(samples)
        if (index > 0) Thread.sleep(50)
        samples += wifiNetwork.tcpLatencyMs()
    }
    return WifiScore.probeStats(samples)
}

internal fun Network.tcpLatencyMs(): Int? = try {
    Socket().use { socket ->
        bindSocket(socket)
        val target = InetSocketAddress("223.5.5.5", 53)
        val start = System.nanoTime()
        socket.connect(target, 600)
        ((System.nanoTime() - start) / 1_000_000).toInt()
    }
} catch (_: Exception) {
    null
}

/**
 * 信道干扰比（dB），只读系统已有的扫描缓存，不主动触发扫描
 * （扫描有系统限流、耗电，首页刷新不该扫）。
 * 没权限、定位关、缓存超过 3 分钟、认不出自家 AP 时一律返回 null，
 * 评分按缺数据处理，绝不把「没数据」算成「没干扰」或「很挤」。
 */
fun readCachedInterferenceDb(context: Context, wifi: WifiState): Double? {
    if (!wifi.connected) return null
    // 没定位权限时 BSSID 是 02:00:00:00:00:00，认不出自家 AP，
    // 硬算会把自家信号当成最强邻居，干扰直接爆表，所以宁可不算
    if (wifi.bssid.isBlank() || wifi.bssid == "02:00:00:00:00:00") return null
    val manager = context.applicationContext
        .getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
    @Suppress("DEPRECATION")
    val results = runCatching { manager.scanResults }.getOrNull().orEmpty()
    val nowUs = SystemClock.elapsedRealtime() * 1000
    val fresh = results.filter { result ->
        val ageUs = nowUs - result.timestamp // timestamp 是开机至今的微秒数
        ageUs in 0..180_000_000L
    }
    if (fresh.isEmpty()) return null
    val own = fresh.firstOrNull { it.BSSID.equals(wifi.bssid, ignoreCase = true) }
    val neighbors = fresh
        .filter { !it.BSSID.equals(wifi.bssid, ignoreCase = true) }
        .filter { bandOf(it.frequency) == wifi.band }
        .map {
            WifiScore.Neighbor(
                it.level, channelOf(it.frequency),
                centerFrequencyMhz = it.centerFreq0,
                widthMhz = channelWidthMhz(it.channelWidth)
            )
        }
    return WifiScore.interferenceDb(
        wifi.rssi, wifi.channel, wifi.band, neighbors,
        ownCenterFrequencyMhz = own?.centerFreq0 ?: 0,
        ownWidthMhz = own?.let { channelWidthMhz(it.channelWidth) } ?: 20
    )
}
