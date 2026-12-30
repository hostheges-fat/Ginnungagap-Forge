package anyfree.tools.wlan

import android.content.Context
import android.net.ConnectivityManager
import android.provider.Settings

/**
 * 系统「私人 DNS」会不会绕过我们的拦截。
 *
 * 只有指定主机名的严格模式才绕：系统解析器只问那个 DoT 服务，
 * 不问通道宣告的 DNS——直连模式下查询根本不进通道，全开模式下
 * 也跳过 DNS 层拦截。自动模式不绕：它试的是通道自己的 DNS，
 * 不支持 DoT 就退回普通查询，照常进通道。所以只报严格模式，
 * 自动/关闭不打扰用户。
 */
sealed interface PrivateDnsState {
    /** 严格模式开着，server 是用户指定的 DoT 主机名（读不到为空）。 */
    data class Strict(val server: String) : PrivateDnsState

    /** 自动或关闭，拦截照常生效。 */
    data object NotStrict : PrivateDnsState

    /** 读不到，不猜。 */
    data object Unknown : PrivateDnsState
}

/** 一张网络的私人 DNS 观察值，纯数据供分类函数测试。 */
data class PrivateDnsObservation(
    val active: Boolean,
    val serverName: String?
)

object PrivateDns {

    /**
     * 纯函数：设置值（private_dns_mode/specifier）与各网络观察值合并判定。
     * 设置值能抓到「配了严格但当前网络还没验证通过」的情况；
     * 观察值兜底厂商改了设置键名的情况。任一来源说严格就是严格。
     */
    fun classify(
        mode: String?,
        specifier: String?,
        observations: List<PrivateDnsObservation>
    ): PrivateDnsState {
        val observedServer = observations
            .firstOrNull { it.active && !it.serverName.isNullOrBlank() }
            ?.serverName?.trim()
        if (mode == "hostname" || observedServer != null) {
            return PrivateDnsState.Strict(
                specifier?.trim()?.takeIf { it.isNotEmpty() } ?: observedServer.orEmpty()
            )
        }
        // off/opportunistic 是明确不严格；mode 为 null 是没改过设置，
        // 系统默认自动，同样不严格——前提是读设置这一步没抛异常，
        // 抛了的走 read() 的兜底，不会以 null 混进来冒充默认。
        if (mode == null || mode == "off" || mode == "opportunistic") {
            return PrivateDnsState.NotStrict
        }
        if (observations.isNotEmpty()) return PrivateDnsState.NotStrict
        return PrivateDnsState.Unknown
    }

    fun read(context: Context): PrivateDnsState {
        val mode: String?
        val specifier: String?
        try {
            mode = Settings.Global.getString(
                context.contentResolver, "private_dns_mode"
            )
            specifier = Settings.Global.getString(
                context.contentResolver, "private_dns_specifier"
            )
        } catch (_: Exception) {
            return readObservationsOnly(context)
        }
        return classify(mode, specifier, observations(context))
    }

    private fun readObservationsOnly(context: Context): PrivateDnsState {
        val observed = observations(context)
        val server = observed
            .firstOrNull { it.active && !it.serverName.isNullOrBlank() }
            ?.serverName?.trim()
        return when {
            server != null -> PrivateDnsState.Strict(server)
            observed.isNotEmpty() -> PrivateDnsState.NotStrict
            else -> PrivateDnsState.Unknown
        }
    }

    private fun observations(context: Context): List<PrivateDnsObservation> =
        runCatching {
            val connectivity =
                context.getSystemService(ConnectivityManager::class.java)
                    ?: return emptyList()
            connectivity.allNetworks.mapNotNull { network ->
                val link = connectivity.getLinkProperties(network)
                    ?: return@mapNotNull null
                PrivateDnsObservation(
                    active = link.isPrivateDnsActive,
                    serverName = link.privateDnsServerName
                )
            }
        }.getOrDefault(emptyList())
}
