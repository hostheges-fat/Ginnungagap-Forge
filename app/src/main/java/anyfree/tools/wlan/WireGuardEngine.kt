package anyfree.tools.wlan

import android.content.Context
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * 握手算不算本次的：时间戳为 0 是没握手；早于本次启动的
 * 是上一条隧道残留的统计，不算。留 2 秒容差防时钟粒度误杀。
 */
internal fun wgHandshakeSeen(
    latestHandshakeEpochMillis: Collection<Long>,
    startedAtEpochMillis: Long
): Boolean = latestHandshakeEpochMillis.any {
    it > 0 && it >= startedAtEpochMillis - 2_000
}

/**
 * 关隧道要确认真关掉：setState(DOWN) 抛异常、或关完查状态
 * 还 UP/查不到，都不算关掉。原先启动异常分支压根不关隧道就
 * 报 FAILED，stop/握手超时则吞掉 DOWN 的异常照报已停/失败——
 * 隧道其实还占着系统 VPN 槽、流量照走旧节点，而所有停止
 * 入口只认 RUNNING/STARTING，FAILED/STOPPED 下界面没有
 * 任何路径能关掉它。现重试几次并验状态；[isUp] 返回 null
 * 是查不到，按没关掉算，宁可留着可关闭状态也不假报。
 * 纯逻辑（动作注入），可单测。
 */
internal fun confirmTunnelDown(
    attempts: Int = 3,
    setDown: () -> Unit,
    isUp: () -> Boolean?,
    pause: () -> Unit = {}
): Boolean {
    repeat(attempts.coerceAtLeast(1)) { index ->
        runCatching { setDown() }
        if (runCatching { isUp() }.getOrNull() == false) return true
        if (index < attempts - 1) runCatching { pause() }
    }
    return false
}

/**
 * 关隧道后的状态：确认关掉才许报失败/已停；没确认就留
 * STARTING——按钮还认它、点下去是再关一次，不把活隧道
 * 藏进没有停止路径的状态里。纯函数。
 */
internal fun wgStatusAfterDownAttempt(
    downConfirmed: Boolean,
    confirmedStatus: EngineStatus
): EngineStatus = if (downConfirmed) confirmedStatus else EngineStatus.STARTING

/**
 * 本 app 不进自己的 WireGuard 隧道，和直连/全开两条通道口径一致。
 * GoBackend 默认不排除本 app：不改的话首页探针、测速、Watt 选路、
 * 节点 ping 全绕国外出口，评分和结论错怪 WiFi，路由器局域网也够不着。
 * 配置原文不动，只在内存里重建 Interface：白名单里有自己就摘掉
 * （摘空了改成只排除自己、其余照走隧道），白名单没自己本来就不进隧道，
 * 原样返回不碰。纯函数，私钥只在 Config 对象里流转，不打印。
 */
internal fun excludeSelfFromTunnel(config: Config, packageName: String): Config {
    val iface = config.getInterface()
    val included = iface.getIncludedApplications()
    if (included.isNotEmpty() && packageName !in included) return config
    val builder = com.wireguard.config.Interface.Builder()
        .addAddresses(iface.getAddresses())
        .addDnsServers(iface.getDnsServers())
        .addDnsSearchDomains(iface.getDnsSearchDomains())
        .setKeyPair(iface.getKeyPair())
    iface.getListenPort().ifPresent { builder.setListenPort(it) }
    iface.getMtu().ifPresent { builder.setMtu(it) }
    val remainingIncluded = included - packageName
    if (remainingIncluded.isNotEmpty()) {
        builder.includeApplications(remainingIncluded)
    } else {
        builder.excludeApplications(iface.getExcludedApplications() + packageName)
    }
    return Config.Builder()
        .setInterface(builder.build())
        .addPeers(config.getPeers())
        .build()
}

/**
 * WireGuard 真内核：官方 tunnel 库的 GoBackend（wireguard-go 用户态实现）。
 *
 * 配置原文只从应用私有目录读进 Config 对象，不进 UI、不进日志；
 * Config.toString() 含私钥，任何地方都不要打印它。
 *
 * 安卓只能开一个 VPN：开 WireGuard 前先关本地通道（拦截/直连/抓包），
 * 反过来开本地通道前也要先关这里。界面负责互斥，这里再兜一层。
 */
object WireGuardEngine {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "anyfree-wireguard").apply { isDaemon = true }
    }

    /** 启停代次：stop 递增，启动流程每步校验，关了不自己重开。 */
    private val generation = GenerationGate()

    @Volatile
    private var backend: GoBackend? = null

    private val _status = MutableStateFlow(EngineStatus.STOPPED)
    val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private val _runningName = MutableStateFlow("")
    val runningName: StateFlow<String> = _runningName.asStateFlow()

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    private var appContextRef: Context? = null

    private val tunnel = object : Tunnel {
        override fun getName(): String = "anyfree"
        override fun onStateChange(newState: Tunnel.State) {
            // 状态以 setState 的结果为准，这里只兜系统侧变化（如被其他 VPN 顶掉）。
            // STARTING 时不反应：切配置先 DOWN 旧隧道也会触发，不能误杀新启动
            if (newState == Tunnel.State.DOWN &&
                _status.value == EngineStatus.RUNNING
            ) {
                generation.invalidate()
                _status.value = EngineStatus.STOPPED
                _runningName.value = ""
                // 被其他 VPN 顶掉：清恢复记录，免得开机又抢回来。
                // context 在 Tunnel 回调里拿不到，靠 stop/start 时存的引用。
                appContextRef?.let {
                    EnginePrefs.clearLastEngineIf(it, LastEngine.WIREGUARD)
                }
            }
        }
    }

    private fun backend(context: Context): GoBackend =
        backend ?: synchronized(this) {
            backend ?: GoBackend(context.applicationContext).also { backend = it }
        }

    /** 关隧道并确认（见 confirmTunnelDown）；backend 都建不出来算没关掉。 */
    private fun bringTunnelDown(wg: GoBackend): Boolean = confirmTunnelDown(
        setDown = { wg.setState(tunnel, Tunnel.State.DOWN, null) },
        isUp = { wg.getState(tunnel) == Tunnel.State.UP },
        pause = { Thread.sleep(200) }
    )

    private fun bringTunnelDown(context: Context): Boolean =
        runCatching { backend(context) }.getOrNull()
            ?.let { bringTunnelDown(it) } ?: false

    fun start(context: Context, config: VpnConfig) {
        NetworkWatch.ensureStarted(context)
        val gen = generation.next()
        _status.value = EngineStatus.STARTING
        lastError = ""
        val appContext = context.applicationContext
        appContextRef = appContext
        executor.execute {
            try {
                if (!generation.isCurrent(gen)) return@execute
                // 只能开一个 VPN，先关本地通道和全开
                LocalVpnService.stop(appContext)
                SingBoxEngine.stop(appContext)
                if (!generation.isCurrent(gen)) return@execute
                val parsed = VpnConfigStore.openStream(appContext, config.fileName)
                    ?.use { Config.parse(it) }
                    ?.let { excludeSelfFromTunnel(it, appContext.packageName) }
                    ?: throw IllegalStateException("配置已删，重新导入")
                if (!generation.isCurrent(gen)) return@execute
                val wg = backend(appContext)
                // 已在跑（切配置）先停再起，GoBackend 同隧道换配置不保证热切换
                if (wg.getState(tunnel) == Tunnel.State.UP) {
                    wg.setState(tunnel, Tunnel.State.DOWN, null)
                }
                if (!generation.isCurrent(gen)) return@execute
                val startedAt = System.currentTimeMillis()
                wg.setState(tunnel, Tunnel.State.UP, parsed)
                // setState 没抛错只代表隧道建起来，不代表节点活着：
                // 轮询握手，握上了才报运行中，超时如实失败不假在线
                if (!awaitHandshake(wg, gen, startedAt)) return@execute
                if (!generation.isCurrent(gen)) {
                    abortTunnel(wg, gen)
                    return@execute
                }
                _runningName.value = config.name
                // 保活记录：开机/重开 app 照这份配置恢复（只记文件名）
                VpnConfigStore.select(appContext, config.fileName)
                EnginePrefs.setLastEngine(appContext, LastEngine.WIREGUARD)
                _status.value = EngineStatus.RUNNING
            } catch (e: Exception) {
                // 已被 stop/新启动取代：状态归那边管，不写失败不抢恢复记录；
                // 被 stop 杀的顺手关隧道，关不掉由排队的 stop 任务再关
                if (!generation.isCurrent(gen)) {
                    if (generation.isStopKilled(gen)) {
                        bringTunnelDown(appContext)
                    }
                    return@execute
                }
                // 异常可能发生在隧道已 UP 之后（握手轮询查状态抛、
                // 握手后落盘抛），也可能旧隧道还活着（切配置解析
                // 先抛）：先关隧道并确认，确认了才报失败。关不掉
                // 留 STARTING 让关闭按钮还在，不报假失败藏活隧道。
                val downConfirmed = bringTunnelDown(appContext)
                if (!generation.isCurrent(gen)) return@execute
                if (downConfirmed) {
                    _runningName.value = ""
                    EnginePrefs.clearLastEngineIf(
                        appContext, LastEngine.WIREGUARD
                    )
                    lastError = friendlyError(e)
                } else {
                    lastError = "关闭失败，再点一次"
                }
                _status.value = wgStatusAfterDownAttempt(
                    downConfirmed, EngineStatus.FAILED
                )
            }
        }
    }

    /**
     * 等握手：15 秒内任一 peer 握上返回 true；超时关隧道置失败返回 false；
     * 代次变了（用户关了/切了新配置）清理后返回 false，调用方直接放弃。
     * 在 executor 线程轮询，不阻塞主线程；stop 任务排在后面，
     * 轮询每 500ms 查代次，关的动作不会被堵满 15 秒。
     */
    private fun awaitHandshake(
        wg: GoBackend,
        gen: Long,
        startedAtEpochMillis: Long
    ): Boolean {
        val deadlineNanos = System.nanoTime() + HANDSHAKE_TIMEOUT_NANOS
        while (true) {
            if (!generation.isCurrent(gen)) {
                abortTunnel(wg, gen)
                return false
            }
            val handshakes = runCatching {
                val stats = wg.getStatistics(tunnel)
                stats.peers().map {
                    stats.peer(it)?.latestHandshakeEpochMillis ?: 0L
                }
            }.getOrDefault(emptyList())
            if (wgHandshakeSeen(handshakes, startedAtEpochMillis)) return true
            if (runCatching { wg.getState(tunnel) }.getOrNull() !=
                Tunnel.State.UP
            ) {
                throw IllegalStateException("节点没响应")
            }
            if (System.nanoTime() >= deadlineNanos) {
                // 超时关隧道同样要确认：关不掉不报失败藏活隧道
                val downConfirmed = bringTunnelDown(wg)
                if (generation.isCurrent(gen)) {
                    if (downConfirmed) {
                        _runningName.value = ""
                        appContextRef?.let {
                            EnginePrefs.clearLastEngineIf(
                                it, LastEngine.WIREGUARD
                            )
                        }
                        lastError = "节点没响应"
                    } else {
                        lastError = "关闭失败，再点一次"
                    }
                    _status.value = wgStatusAfterDownAttempt(
                        downConfirmed, EngineStatus.FAILED
                    )
                }
                return false
            }
            runCatching { Thread.sleep(500) }
        }
    }

    /** 代次已变的启动放弃：是被 stop 杀的才关隧道，被新启动取代的留给新启动换。 */
    private fun abortTunnel(wg: GoBackend, gen: Long) {
        // 关不掉由排队的 stop 任务再关并定状态，这里不抢着写
        if (generation.isStopKilled(gen)) bringTunnelDown(wg)
    }

    fun stop(context: Context) {
        val appContext = context.applicationContext
        appContextRef = appContext
        // 先递增代次：启动/握手轮询中点关，流程自己放弃不重开
        val gen = generation.invalidate()
        // 用户主动关：先清恢复记录，开机不再自己连回来
        EnginePrefs.clearLastEngineIf(appContext, LastEngine.WIREGUARD)
        if (_status.value == EngineStatus.STOPPED) return
        executor.execute {
            // 已有新启动取代这次关闭：隧道留给新启动换，不写状态
            if (!generation.isCurrent(gen)) return@execute
            // 关隧道要确认：DOWN 抛异常还报已停，活隧道就藏进
            // 没有停止路径的状态（stop 还会因 STOPPED 直接返回）
            val downConfirmed = bringTunnelDown(appContext)
            if (!generation.isCurrent(gen)) return@execute
            if (downConfirmed) {
                _runningName.value = ""
                lastError = ""
            } else {
                lastError = "关闭失败，再点一次"
            }
            _status.value = wgStatusAfterDownAttempt(
                downConfirmed, EngineStatus.STOPPED
            )
        }
    }

    /** 累计收发字节，查不到返回 null。界面定时刷。 */
    fun trafficBytes(context: Context): Pair<Long, Long>? {
        if (_status.value != EngineStatus.RUNNING) return null
        return runCatching {
            val stats = backend(context.applicationContext).getStatistics(tunnel)
            stats.totalRx() to stats.totalTx()
        }.getOrNull()
    }

    private fun friendlyError(e: Exception): String = when (e) {
        is BadConfigException -> "配置不兼容，换一份"
        is BackendException -> when (e.reason) {
            BackendException.Reason.VPN_NOT_AUTHORIZED -> "未授权"
            BackendException.Reason.DNS_RESOLUTION_FAILURE ->
                "服务器解析失败"
            BackendException.Reason.UNABLE_TO_START_VPN,
            BackendException.Reason.TUN_CREATION_ERROR -> "启动失败，重启再试"
            else -> "连接失败，换一份"
        }
        is IllegalStateException -> e.message ?: "连接失败"
        else -> "连接失败，换一份"
    }

    private const val HANDSHAKE_TIMEOUT_NANOS = 15_000_000_000L
}
