package anyfree.tools.wlan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 网络切换感知：家里 WiFi 切到流量、或换到另一台 WiFi 时，
 * 上一张网测出来的优选 IP、节点延迟和 DNS 应答缓存就不作数了——
 * IP 可能变慢甚至不通，还按旧结果应答只会把直连拖垮。切网后清掉，
 * 直连通道开着就立刻在新网上重测优选。
 *
 * 只认底层网络：自己的通道（和别人的 VPN）不算切网，
 * 开关优化不能把刚测好的结果清掉。
 *
 * 通道开着时系统默认网络就是自己的 VPN，只听默认网络的话，
 * 底层 WiFi 切流量时默认网还是那条 VPN、事件要么不来要么被
 * 当成 VPN 丢掉，切网永远判不出来——而通道正是 24 小时开着的。
 * 所以监听所有非 VPN 的联网网络，每次事件后重新挑当前底层网
 * 再判指纹，开关通道本身不触发清理。
 */

/** 一张网的指纹：接口、DNS、网关、本机 IPv4。同一台路由器重连指纹不变，不误清。纯函数。 */
fun networkFingerprint(
    interfaceName: String?,
    dnsServers: List<String>,
    gateways: List<String>,
    ipv4Addresses: List<String> = emptyList()
): String = listOf(
    interfaceName.orEmpty(),
    dnsServers.distinct().sorted().joinToString(","),
    gateways.distinct().sorted().joinToString(","),
    // 换到另一台同网段路由器时接口/DNS/网关都可能一样，本机地址通常不同；
    // 只收 IPv4，IPv6 临时地址会自己轮换，收了会没事清缓存
    ipv4Addresses.distinct().sorted().joinToString(",")
).joinToString("|")

/**
 * 切网判定。第一张网只是基线（进程刚起缓存本来就空，不用清）；
 * 之后指纹变了才算切网。VPN 网络和没指纹的事件一律忽略，
 * 断网不算切网——回到同一张网缓存还能用，切到新网时自然会触发。
 */
class NetworkChangeTracker {
    private var lastFingerprint: String? = null
    private var activeHandle: Long? = null
    private var needsRefresh = false

    internal fun onLinkInterrupted(handle: Long): Boolean {
        if (handle != activeHandle) return false
        needsRefresh = true
        return true
    }

    internal fun onPhysicalLink(fingerprint: String?, validated: Boolean, handle: Long? = null): Boolean {
        activeHandle = handle
        val identity = fingerprint?.takeUnless { it.isBlank() }?.let { "$handle:$it" }
        val changed = onNetwork(identity, isVpn = false)
        val ready = validated && !fingerprint.isNullOrBlank()
        val recovered = needsRefresh && ready
        needsRefresh = !ready
        return changed || recovered
    }

    /** 返回 true 表示真的换了一张网，调用方该清缓存了。 */
    fun onNetwork(fingerprint: String?, isVpn: Boolean): Boolean {
        if (isVpn || fingerprint.isNullOrBlank()) return false
        val previous = lastFingerprint
        lastFingerprint = fingerprint
        return previous != null && previous != fingerprint
    }
}

internal class PoolRetest(private val delayMs: Long = 750L) : AutoCloseable {
    private val executor = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "anyfree-urltest").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var pending: ScheduledFuture<*>? = null

    @Synchronized
    fun schedule(test: () -> Unit) {
        if (executor.isShutdown) return
        cancel()
        pending = executor.schedule({ test() }, delayMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun cancel() {
        pending?.cancel(false)
        pending = null
    }

    @Synchronized
    override fun close() {
        cancel()
        executor.shutdown()
    }
}

internal data class PhysicalLink(
    val handle: Long,
    val name: String,
    val index: Int,
    val metered: Boolean,
    val validated: Boolean,
    val permitsExit: Boolean = true,
    val revision: Long = 0L
) {
    val canCheckExit: Boolean get() = permitsExit && handle != 0L && index >= 0 && name.isNotEmpty()

    fun samePath(other: PhysicalLink?): Boolean = other != null && handle == other.handle &&
        index == other.index && name == other.name && revision == other.revision && canCheckExit == other.canCheckExit

    fun needsPoolTest(previous: PhysicalLink?): Boolean =
        canCheckExit && (!samePath(previous) || (validated && previous?.validated == false))

    fun restartExitCheck(previous: PhysicalLink?, phase: ExitPhase): Boolean {
        if (!canCheckExit || !samePath(previous)) return true
        return needsPoolTest(previous) && when (phase) {
            ExitPhase.CHECKING, ExitPhase.RETRYING, ExitPhase.VERIFIED, ExitPhase.DISCONNECTED -> false
            else -> true
        }
    }

    val permitsBackgroundCheck: Boolean get() = canCheckExit && validated && !metered

    fun canRefreshAfterSleep(expected: Long): Boolean = expected == handle && permitsBackgroundCheck
}

internal class NetworkAccess {
    private val blocked = CopyOnWriteArraySet<Long>()

    fun setBlocked(handle: Long, restricted: Boolean): Boolean =
        if (restricted) blocked.add(handle) else blocked.remove(handle)

    fun usable(handle: Long, validated: Boolean, suspended: Boolean): Boolean =
        validated && !suspended && handle !in blocked

    fun permitsExit(handle: Long, status: WifiAccess, suspended: Boolean): Boolean =
        (status == WifiAccess.VALIDATED || status == WifiAccess.UNVERIFIED) && !suspended && handle !in blocked
}

private fun NetworkCapabilities.suspended() = Build.VERSION.SDK_INT >= 28 &&
    !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)

/** 一张底层网络的候选信息，纯数据方便单测挑网逻辑。 */
data class UnderlyingCandidate<T>(
    val value: T,
    val isWifiOrEthernet: Boolean,
    val isValidated: Boolean,
    val isNotMetered: Boolean,
    val fingerprint: String? = null,
    val permitsExit: Boolean = isValidated,
    val properties: android.net.LinkProperties? = null
)

/**
 * 从候选里挑当前真正走流量的底层网。已验证连通的优先——WiFi 连着
 * 但没网（要登录/宽带断了）时系统实际走流量，拿 WiFi 判切网和
 * 报默认网卡都会判错；同为已验证时 WiFi/有线优先于流量；
 * 都没验证时也先 WiFi/有线。纯函数。
 */
fun <T> pickUnderlying(candidates: List<UnderlyingCandidate<T>>): UnderlyingCandidate<T>? =
    candidates.sortedWith(
        compareByDescending<UnderlyingCandidate<T>> { it.isValidated }
            .thenByDescending { it.permitsExit }
            .thenByDescending { it.isWifiOrEthernet }
            .thenByDescending { it.isNotMetered }
    ).firstOrNull()

/**
 * 现在所有非 VPN 的联网网络。通道开着时默认网络是自己的 VPN，
 * 底层网只能从这里挑。读不到返回空，调用方当没数据不猜。
 */
fun underlyingCandidates(
    connectivity: ConnectivityManager
): List<UnderlyingCandidate<Network>> = runCatching {
    connectivity.allNetworks.mapNotNull { network ->
        val capabilities = connectivity.getNetworkCapabilities(network)
            ?: return@mapNotNull null
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return@mapNotNull null
        }
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return@mapNotNull null
        }
        val link = connectivity.getLinkProperties(network)
        val fingerprint = link?.let {
            val dns = it.dnsServers.map { server -> server.hostAddress.orEmpty() }
            val gateways = it.routes.mapNotNull { route -> route.gateway?.hostAddress }
            // 链路属性还没齐（没 DNS 没网关）先不给指纹，免得把半成品当基线
            if (dns.isEmpty() && gateways.isEmpty()) null
            else networkFingerprint(
                it.interfaceName,
                dns,
                gateways,
                it.linkAddresses.mapNotNull { address ->
                    address.address.hostAddress?.takeIf { host -> '.' in host }
                }
            )
        }
        UnderlyingCandidate(
            value = network,
            isWifiOrEthernet =
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            isValidated = NetworkWatch.usable(network, capabilities),
            isNotMetered = capabilities.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_NOT_METERED
            ),
            fingerprint = fingerprint,
            permitsExit = NetworkWatch.permitsExit(network, capabilities),
            properties = link
        )
    }
}.getOrDefault(emptyList())

object NetworkWatch {
    private val tracker = NetworkChangeTracker()
    private val access = NetworkAccess()
    private val observers = CopyOnWriteArraySet<(UnderlyingCandidate<Network>?) -> Unit>()
    private val wifiNetworks = MutableStateFlow<Map<Long, WifiAccess>>(emptyMap())
    internal val wifiLinks = wifiNetworks.asStateFlow()
    private val handler by lazy {
        Handler(HandlerThread("anyfree-network").apply { start() }.looper)
    }
    private var checkScheduled = false
    private val main by lazy { Handler(android.os.Looper.getMainLooper()) }
    @Volatile internal var validated = false
        private set

    @Volatile
    private var started = false

    @Volatile
    private var appContext: Context? = null

    internal fun usable(network: Network, caps: NetworkCapabilities) =
        access.usable(network.networkHandle, caps.wifiAccess() == WifiAccess.VALIDATED, caps.suspended())

    internal fun permitsExit(network: Network, caps: NetworkCapabilities) =
        access.permitsExit(network.networkHandle, caps.wifiAccess(), caps.suspended())

    internal fun observeInterface(observer: (UnderlyingCandidate<Network>?) -> Unit): () -> Unit {
        observers.add(observer)
        return { observers.remove(observer) }
    }

    /**
     * 进程里只注册一次，之后常驻：通道在后台跑时切网也要清。
     * 界面、直连通道、全开通道启动时都调，谁先起来谁注册。
     */
    fun ensureStarted(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            appContext = context.applicationContext
            val connectivity =
                context.applicationContext.getSystemService(ConnectivityManager::class.java)
                    ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = scheduleCheck(connectivity)

                override fun onLost(network: Network) {
                    access.setBlocked(network.networkHandle, false)
                    interruptLink(network.networkHandle)
                    wifiNetworks.value -= network.networkHandle
                    scheduleCheck(connectivity)
                }

                override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                    if (!access.setBlocked(network.networkHandle, blocked)) return
                    if (blocked) interruptLink(network.networkHandle)
                    scheduleCheck(connectivity)
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: android.net.LinkProperties
                ) = scheduleCheck(connectivity)

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    val handle = network.networkHandle
                    if (!usable(network, networkCapabilities)) {
                        interruptLink(handle)
                    }
                    if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        val access = networkCapabilities.wifiAccess()
                        if (wifiNetworks.value[handle] != access) wifiNetworks.value += handle to access
                    } else {
                        wifiNetworks.value -= handle
                    }
                    scheduleCheck(connectivity)
                }
            }
            // 听底层网不听默认网：通道开着时默认网是自己的 VPN，
            // 底层切换在默认网回调里看不见
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            started = runCatching { connectivity.registerNetworkCallback(request, callback, handler) }.isSuccess
            handler.post { check(connectivity) }
        }
    }

    private fun interruptLink(handle: Long) {
        if (tracker.onLinkInterrupted(handle) && validated) {
            validated = false
            NodeProbe.clearLatencies()
            main.post { AutoOptimize.onLinkLost() }
        }
    }

    private fun scheduleCheck(connectivity: ConnectivityManager) {
        if (checkScheduled) return
        checkScheduled = true
        handler.postDelayed({
            checkScheduled = false
            check(connectivity)
        }, 1200)
    }

    internal fun recheck(complete: (UnderlyingCandidate<Network>?) -> Unit) {
        val app = appContext
        if (app != null && !started) ensureStarted(app)
        val connectivity = app?.getSystemService(ConnectivityManager::class.java)
        if (connectivity == null) {
            validated = false
            complete(null)
            return
        }
        handler.post {
            val best = check(connectivity)
            main.post { complete(best) }
        }
    }

    private fun check(connectivity: ConnectivityManager): UnderlyingCandidate<Network>? {
        val best = pickUnderlying(underlyingCandidates(connectivity))
        val changed = tracker.onPhysicalLink(best?.fingerprint, best?.isValidated == true, best?.value?.networkHandle)
        val ready = best?.isValidated == true
        val wasReady = validated
        if (!ready) validated = false
        if (changed || wasReady && !ready) NodeProbe.clearLatencies()
        if (changed) {
            DnsNetwork.onNetworkChanged()
            WattRoute.onNetworkChanged()
            // 全开配置里烘着上一张网的优选 IP，切网必须换新网的
            appContext?.let { SingBoxEngine.onNetworkChanged(it) }
        }
        validated = ready
        observers.forEach { observer -> observer(best) }
        if (ready && (changed || !wasReady)) {
            appContext?.let { app -> main.post { AutoOptimize.onLinkReady(app) } }
        } else if (!ready && wasReady) {
            main.post { AutoOptimize.onLinkLost() }
        }
        return best
    }
}
