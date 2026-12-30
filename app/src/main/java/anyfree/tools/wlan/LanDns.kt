package anyfree.tools.wlan

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import anyfree.tools.core.LanDomains

/**
 * 当前网络自己的 DNS（路由器下发的那几台）：内网名只问它。
 *
 * 难点是通道开着时默认网络就是自己的 VPN，它的 DNS 是通道地址
 * （10.8.0.1 一类），照着问等于问自己。所以只看底层网络：
 * 排除 VPN 传输、要能联网的，WiFi/有线优先于流量（家里开着
 * 优化时内网名该问家里路由器，不是运营商），同类里已验证
 * 连通的优先。判定口径在 core LanDomains，这里只负责取数。
 */

/** 一张底层网络的候选信息，纯数据方便单测挑网逻辑。 */
data class LanNetworkCandidate(
    val isWifiOrEthernet: Boolean,
    val isValidated: Boolean,
    val dnsServers: List<String>
)

/** 从候选网络里挑一张网的可用 DNS；一张都没有返回空。纯函数。 */
fun pickLanDnsServers(candidates: List<LanNetworkCandidate>): List<String> {
    val ranked = candidates
        .map { it to LanDomains.pickLanDns(it.dnsServers) }
        .filter { it.second.isNotEmpty() }
        .sortedWith(
            compareByDescending<Pair<LanNetworkCandidate, List<String>>> {
                it.first.isWifiOrEthernet
            }.thenByDescending { it.first.isValidated }
        )
    return ranked.firstOrNull()?.second.orEmpty()
}

object LanDns {

    /**
     * 现在问内网名该问谁。每次现读不缓存：切网后立刻是新网的
     * 路由器，不拿上一张网的地址硬问。读不到返回空，调用方
     * 本地失败，绝不退回公共 DNS。
     */
    fun currentServers(context: Context): List<String> {
        val connectivity =
            context.getSystemService(ConnectivityManager::class.java)
                ?: return emptyList()
        val candidates = runCatching {
            connectivity.allNetworks.mapNotNull { network ->
                val capabilities =
                    connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return@mapNotNull null
                }
                if (!capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_INTERNET
                    )
                ) {
                    return@mapNotNull null
                }
                val link = connectivity.getLinkProperties(network)
                    ?: return@mapNotNull null
                LanNetworkCandidate(
                    isWifiOrEthernet =
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                    isValidated = capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED
                    ),
                    dnsServers = link.dnsServers.mapNotNull { it.hostAddress }
                )
            }
        }.getOrDefault(emptyList())
        return pickLanDnsServers(candidates)
    }
}
