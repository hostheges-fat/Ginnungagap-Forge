package anyfree.tools.wlan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.OsConstants
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification as LibboxNotification
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface

internal fun interfacePrefix(address: InetAddress?, prefixLength: Int): String? {
    if (address == null || prefixLength !in 0..(address.address.size * 8)) return null
    val host = address.hostAddress?.substringBefore('%')?.takeIf { it.isNotEmpty() } ?: return null
    return "$host/$prefixLength"
}

/**
 * sing-box 全开通道：一个 TUN 同时做内地直连、国际 WireGuard、广告拦截。
 *
 * 平台层只做安卓的事：建 TUN 把 fd 给 libbox、出站 socket protect 防套娃、
 * 默认网络变化通知内核、枚举网卡。路由/分流/拦截全在 sing-box 配置里
 * （core/SingBoxConfig 生成，含私钥，只落私有目录）。
 *
 * 参考官方 sing-box-for-android 的 VPNService/BoxService 形态改写，
 * 按本机 libbox.aar（singbox-android/libbox 1.14.10）的 gomobile 接口实现。
 */
class SingBoxVpnService : VpnService(), PlatformInterface, CommandServerHandler {
    private val handoff = VpnHandoff(this)

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "anyfree-singbox").apply { isDaemon = true }
    }

    @Volatile
    private var commandServer: CommandServer? = null

    /** 订阅状态拿累计流量、订阅连接事件喂抓包；连不上不影响通道本身。 */
    @Volatile
    private var statusClient: CommandClient? = null

    /** 订阅代次门：旧订阅晚到的回调/收尾不许清掉新订阅（见 StatusClientGate）。 */
    private val statusGate = StatusClientGate()
    private val statusLock = Any()

    /** 通道在跑就该有订阅：断了自动重连，主动停通道才取消。 */
    @Volatile
    private var statusWanted = false
    private val statusReconnectExecutor =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "anyfree-status-reconnect").apply { isDaemon = true }
        }
    private var statusReconnectFuture: java.util.concurrent.ScheduledFuture<*>? = null
    private val statusRecovery = StatusRecovery(ElapsedTask(SystemClock::elapsedRealtime, { task, delay ->
        statusReconnectFuture = runCatching {
            statusReconnectExecutor.schedule({ executeOnEngine(task::run) }, delay, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.getOrNull()
        statusReconnectFuture != null
    }, {
        statusReconnectFuture?.cancel(false)
        statusReconnectFuture = null
    })) { AutoOptimize.history.record(it) }

    /** connect 挂住的看门狗：时限内没 connected 回调就判死重连。 */
    private val statusConnectGuard = StatusConnectGuard()
    @Volatile
    private var statusWatchdogFuture: java.util.concurrent.ScheduledFuture<*>? = null

    /** 全开抓包去重：快照和重复事件不重复记、不重复计数。 */
    private val seenConnections = SeenConnections()
    private val connActions = ConnActionRegistry()

    /** 包名 → 应用名缓存，抓包每条连接都查 PackageManager 太贵。 */
    private val appLabelCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile
    private var tunFd: ParcelFileDescriptor? = null

    /** 内核真在跑：重载校验失败时靠它决定保旧通道还是整体失败。 */
    @Volatile
    private var coreRunning: Boolean = false

    private var stopInterfaceWatch: (() -> Unit)? = null
    @Volatile private var destroyed = false

    @Volatile
    private var interfaceListener: InterfaceUpdateListener? = null

    /** 上次报给内核的默认网卡，同网卡重复事件不重复报。 */
    @Volatile
    private var lastReportedInterface: PhysicalLink? = null
    private var continuity = InterfaceContinuity()
    private val interfaceLookup = InterfaceLookupRetry(android.os.Handler(android.os.Looper.getMainLooper()))

    @Volatile private var ownedGeneration: Long? = null
    private val poolRetest = PoolRetest(1_100L)
    private var exitDeadline: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile private var exitRound = 0L
    private var wakePath: PhysicalLink? = null
    private var exitSinceSec = 0L
    @Volatile private var exitLease: ExitLease? = null
    @Volatile private var dnsWatch: ExitDnsWatch? = null
    @Volatile private var trafficWatch: ExitTrafficWatch? = null
    private var webReply = false
    private var latestExit: ExitSnapshot? = null
    private val exitBackoff = ExitBackoff()
    private val exitRecovery = ExitRecovery { AutoOptimize.history.record(it) }
    private var splitConfirmed = false
    private var returningFromDirect = false
    @Volatile private var checkedAtMs = 0L
    @Volatile private var sleep = SplitSleep()
    private val wake = WakeRecovery(this, resting = { screenOff -> powerChanged(screenOff) }) { asleep ->
        powerChanged(asleep = asleep)
    }

    private fun powerChanged(screenOff: Boolean = false, asleep: Long? = null) {
        val owner = ownedGeneration ?: return
        val now = SystemClock.elapsedRealtime()
        val wallSec = System.currentTimeMillis() / 1000L
        val blocks = BlockStats.loadedTotal
        executeOnEngine {
            if (owner != ownedGeneration || !exitLive() || !SingBoxEngine.isCurrentGeneration(owner)) return@executeOnEngine
            if (screenOff) sleep.screenOff(blocks)
            if (asleep != null) {
                sleep.screenOn(now, wallSec, asleep, blocks, now - checkedAtMs)?.let { SingBoxEngine.reportWake(owner, it) }
                statusRecovery.resume()
                exitRecovery.wake()
                statusConnectGuard.afterSleep(SystemClock.uptimeMillis(), SystemClock.elapsedRealtime())
                    ?.let(::watchStatusPulse)
            }
            if (screenOff) syncPower() else reconcileSleep(owner)
        }
    }

    private fun reconcileSleep(owner: Long) {
        val policy = syncPower()
        if (sleep.deferred) return
        fun due(): Boolean {
            val now = SystemClock.elapsedRealtime()
            val phase = SingBoxEngine.exit.value.phase
            val duration = if (sleep.wakePending(now)) LONG_SLEEP_MS else 0L
            return phase != ExitPhase.NO_REPLY && needsExitRefresh(duration, now - checkedAtMs, phase)
        }
        val parked = SingBoxEngine.exit.value.phase == ExitPhase.STANDBY
        if (!parked && !(policy.allowAutomatic && due()) && NetworkWatch.validated && lastReportedInterface?.canCheckExit == true) return
        val session = sleep
        NetworkWatch.recheck { best ->
            if (best == null || !best.permitsExit) return@recheck
            executeOnEngine {
                if (!exitLive() || session !== sleep || sleep.deferred || owner != ownedGeneration ||
                    !SingBoxEngine.isCurrentGeneration(owner)) return@executeOnEngine
                val link = lastReportedInterface ?: return@executeOnEngine
                if (link.handle != best.value.networkHandle || !link.canCheckExit) return@executeOnEngine
                if (parked && SingBoxEngine.exit.value.phase == ExitPhase.STANDBY) {
                    startExitCheck(fresh = true, retry = false, wakeLink = wakePath)
                } else if (due() && best.isValidated && best.isNotMetered && link.permitsBackgroundCheck &&
                    NetworkWatch.validated && networkWindowOpen()) startExitCheck(fresh = true, wakeLink = link)
            }
        }
    }

    /**
     * 往引擎单线程排任务。onDestroy 后池子已关，晚到的
     * serviceStop/serviceReload/onRevoke 再排会抛
     * RejectedExecutionException 把进程带崩；实例已死，
     * 这些回调本来就没什么可做的，吞掉即可。
     */
    private fun executeOnEngine(task: () -> Unit) {
        runCatching { executor.execute(task) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RETEST) {
            val requested = intent.getLongExtra(EXTRA_GENERATION, 0L)
            if (ownedGeneration == null) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            executeOnEngine {
                if (coreRunning && statusWanted && SingBoxEngine.isCurrentGeneration(requested)) {
                    exitRecovery.reset()
                    exitBackoff.clear()
                    startExitCheck(fresh = true)
                }
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            val requested = intent.getLongExtra(EXTRA_GENERATION, 0L)
            if (requested != 0L && !SingBoxEngine.isCurrentGeneration(requested)) {
                return if (anyEngineActive(SingBoxEngine.status.value)) START_STICKY else START_NOT_STICKY
            }
            handoff.cancel()
            if (requested == 0L) {
                AutoOptimize.cancelUserIntent(this)
                LocalVpnService.stop(this)
            }
            // 作废在途启动/重载，关了不自己重开
            val gen = if (requested != 0L) requested else SingBoxEngine.invalidateGeneration()
            ownedGeneration = null
            EnginePrefs.clearLastEngineIf(this, LastEngine.SINGBOX)
            executeOnEngine { shutdown(gen) }
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START) {
            if (ownedGeneration != null && anyEngineActive(SingBoxEngine.status.value)) return START_STICKY
            return requireNotNull(handoff.systemStart(LastEngine.SINGBOX, intent == null, startId) {
                startForegroundWithNotice("", restoring = true)
            })
        }
        val configName = intent?.getStringExtra(EXTRA_CONFIG_NAME).orEmpty()
        val gen = intent?.getLongExtra(
            EXTRA_GENERATION, SingBoxEngine.currentGeneration()
        ) ?: SingBoxEngine.currentGeneration()
        // 启动意图已被停止/更新的启动取代：不碰状态不拉前台
        if (!SingBoxEngine.bindService(gen)) {
            if (coreRunning || ownedGeneration != null) return START_STICKY
            stopSelf(startId)
            return START_NOT_STICKY
        }
        handoff.cancel()
        ownedGeneration = gen
        // 开机恢复不经界面：切网感知也要在
        NetworkWatch.ensureStarted(this)
        wake.start()
        val noticeName = SingBoxEngine.runningName.value.takeIf { coreRunning } ?: configName
        if (runCatching { startForegroundWithNotice(noticeName) }.isFailure) {
            executeOnEngine {
                if (!SingBoxEngine.isCurrentGeneration(gen)) return@executeOnEngine
                SingBoxEngine.deleteConfigFileIfGeneration(this, gen)
                if (!coreRunning || !SingBoxEngine.onReloadRejected(gen, "未能更新后台服务")) {
                    failStart("无法在后台运行", gen)
                }
            }
            return if (coreRunning) START_STICKY else START_NOT_STICKY
        }
        executeOnEngine {
            try {
                startCore(gen)
            } catch (_: LinkageError) {
                failStart("分流内核无法载入", gen)
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        val gen = SingBoxEngine.invalidateOwnedGeneration(ownedGeneration ?: return) ?: return
        ownedGeneration = null
        EnginePrefs.clearLastEngineIf(this, LastEngine.SINGBOX)
        executeOnEngine { shutdown(gen) }
    }

    override fun onDestroy() {
        destroyed = true
        wake.stop()
        stopInterfaceMonitor()
        handoff.cancel()
        val shutdownGen = ownedGeneration?.let(SingBoxEngine::invalidateOwnedGeneration)
        ownedGeneration = null
        executeOnEngine {
            if (shutdownGen != null && SingBoxEngine.isCurrentGeneration(shutdownGen)) {
                recoverInterruption(shutdownGen)
            } else releaseCore()
        }
        // executor 用 shutdown()：已排队的 shutdown 照常跑完再退；
        // 重连池直接 shutdownNow，待触发的重连随实例一起作废。
        statusWanted = false
        poolRetest.close()
        statusWatchdogFuture?.cancel(false)
        statusWatchdogFuture = null
        statusReconnectExecutor.shutdownNow()
        executor.shutdown()
        super.onDestroy()
    }

    private fun startCore(gen: Long) {
        if (!SingBoxEngine.isCurrentGeneration(gen)) {
            abortStart(gen)
            return
        }
        val hadRunningCore = coreRunning && SingBoxEngine.primaryFileName != null
        // 第一阶段只读+校验新配置，不碰旧内核：校验失败旧通道继续跑
        val content = try {
            val configFile = File(filesDir, "sing-box/config.json")
            if (!configFile.exists()) error("配置未生成")
            // 封顶读：残留/损坏的大文件不整读进内存
            val text = configFile.inputStream().use {
                readBytesCapped(it, MAX_SINGBOX_CONFIG_BYTES)
            }?.toString(Charsets.UTF_8) ?: error("配置未生成")
            // 配置先过内核校验，错了直接说，不等 TUN 建起来才断网
            setupLibboxOnce()
            Libbox.checkConfig(text)
            text
        } catch (e: Exception) {
            when {
                !SingBoxEngine.isCurrentGeneration(gen) -> abortStart(gen)
                hadRunningCore && SingBoxEngine.onReloadRejected(gen, friendlyError(e)) -> {
                    // 重载被拒：删掉新配置（含私钥），旧内核/状态原样保留
                    SingBoxEngine.deleteConfigFileIfGeneration(this, gen)
                    updateNotice(SingBoxEngine.runningName.value)
                }
                else -> failStart(friendlyError(e), gen)
            }
            return
        }
        if (!SingBoxEngine.isCurrentGeneration(gen)) {
            abortStart(gen)
            return
        }
        // 第二阶段校验已通过，才停旧起新（startOrReloadService 内部换）
        var failure: String? = null
        try {
            val server = commandServer ?: Libbox.newCommandServer(this, this).also {
                it.start()
                commandServer = it
            }
            val override = OverrideOptions().apply {
                // 自己的流量不进通道，防回环（规则集下载、Proton 入口都直连）
                excludePackage = stringIterator(listOf(packageName))
            }
            if (!SingBoxEngine.beginApply(gen)) {
                abortStart(gen)
                return
            }
            val recovering = !hadRunningCore && EnginePrefs.inFallback(this)
            if (recovering && TunnelState.status.value == EngineStatus.RUNNING && !NetworkWatch.validated) {
                failure = "网络未就绪"
                return
            }
            LocalVpnService.stop(this)
            WireGuardEngine.stop(this)
            stopStatusClient()
            exitSinceSec = System.currentTimeMillis() / 1000
            server.startOrReloadService(content, override)
            coreRunning = true
            if (!SingBoxEngine.setRunning(gen)) {
                runCatching { commandServer?.closeService() }
                coreRunning = false
                return
            }
            updateNotice(SingBoxEngine.runningName.value)
            if (SingBoxEngine.isCurrentGeneration(gen)) {
                AlwaysOnState.update(this, LastEngine.SINGBOX)
                EnginePrefs.setLastEngine(this, LastEngine.SINGBOX)
                returningFromDirect = recovering || (hadRunningCore && returningFromDirect)
                splitConfirmed = false
            }
            statusWanted = true
            startStatusClient()
            startExitCheck(fresh = false)
        } catch (e: Exception) {
            if (!SingBoxEngine.isCurrentGeneration(gen)) {
                // 已被取代：内核状态不明，关干净让新启动/关闭收尾接手
                stopStatusClient()
                runCatching { commandServer?.closeService() }
                runCatching { commandServer?.close() }
                commandServer = null
                coreRunning = false
                abortStart(gen)
            } else {
                failure = friendlyError(e)
            }
        } finally {
            if (failure == null) SingBoxEngine.finishApply(this, gen) else failStart(failure, gen)
        }
    }

    /** 启动被代次作废：被 stop 杀的做收尾，被新启动取代的什么都不碰。 */
    private fun abortStart(gen: Long) {
        if (!SingBoxEngine.isStopKilledGeneration(gen)) return
        SingBoxEngine.deleteConfigFileIfStopKilled(this, gen)
        if (!coreRunning) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        // coreRunning 时 shutdown 任务排在后面，关内核/停前台归它
    }

    /** 整体启动失败（没有旧通道可保）：删含私钥配置，退回直连。 */
    private fun failStart(reason: String, gen: Long) {
        if (!SingBoxEngine.setFailed(gen, reason)) return
        EnginePrefs.clearLastEngineIf(this, LastEngine.SINGBOX)
        SingBoxEngine.deleteConfigFileIfGeneration(this, gen)
        releaseCore()
        SingBoxEngine.finishApply(this, gen)
        if (SingBoxEngine.canFallBack(gen)) AutoOptimize.fallbackToDirect(this, gen)
    }

    private fun releaseCore() {
        AlwaysOnState.clearIf(this)
        stopStatusClient()
        runCatching { commandServer?.closeService() }
        runCatching { commandServer?.close() }
        commandServer = null
        coreRunning = false
        runCatching { tunFd?.close() }
        tunFd = null
    }

    private fun shutdown(gen: Long) {
        if (!SingBoxEngine.isCurrentGeneration(gen)) return
        releaseCore()
        if (!SingBoxEngine.isCurrentGeneration(gen)) return
        // 含主+备胎私钥的配置随停引擎一起删
        SingBoxEngine.deleteConfigFileIfGeneration(this, gen)
        // FAILED 保留：退回直连后界面还要说清 VPN 为什么挂了
        if (SingBoxEngine.status.value != EngineStatus.FAILED) {
            SingBoxEngine.setStopped(gen)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun friendlyError(e: Exception): String {
        val message = e.message.orEmpty().lowercase()
        return when {
            message.contains("missing vpn permission") ||
                message.contains("not prepared") -> "未授权"
            message.contains("empty direct outbound") -> "直连配置与分流内核不兼容"
            message.contains("download") -> "分流规则下载失败，请检查网络"
            message.contains("rule-set") || message.contains("rule_set") -> "无法加载分流规则"
            message.contains("dns-transport") -> "无法启动域名解析服务"
            message.contains("open tun") || message.contains("establish") -> "系统未能建立 VPN 通道"
            message.contains("wireguard") || message.contains("openvpn") -> "节点启动失败，请换一个节点"
            message.contains("parse") || message.contains("decode") ||
                message.contains("invalid") -> "配置不兼容，换一份"
            else -> "启动失败，换配置或重启"
        }
    }

    // ---- CommandServerHandler ----

    override fun serviceStop() {
        val gen = SingBoxEngine.invalidateOwnedGeneration(ownedGeneration ?: return) ?: return
        ownedGeneration = null
        executeOnEngine { recoverInterruption(gen) }
    }

    private fun recoverInterruption(gen: Long) {
        if (!SingBoxEngine.isCurrentGeneration(gen)) return
        val interrupted = shouldRecoverSplitStop(EnginePrefs.lastEngine(this), SingBoxEngine.status.value,
            EnginePrefs.vpnDisabled(this))
        shutdown(gen)
        if (interrupted) AutoOptimize.fallbackToDirect(this, gen, interrupted = true)
    }

    override fun serviceReload() {
        SingBoxEngine.reloadFromService(this, ownedGeneration ?: return)
    }

    override fun getSystemProxyStatus(): SystemProxyStatus =
        SystemProxyStatus().apply {
            available = false
            enabled = false
        }

    override fun setSystemProxyEnabled(enabled: Boolean) = Unit

    override fun writeDebugMessage(message: String) = Unit

    override fun connectSSHAgent(): Int = error("不支持")

    override fun triggerNativeCrash() = Unit

    // ---- CommandClientHandler：只收状态流量，其余订阅没开不会来 ----

    private fun startStatusClient() {
        if (destroyed || !statusWanted || !coreRunning || ownedGeneration == null) return
        val token = statusGate.tryBegin() ?: return
        statusConnectGuard.begin(token)
        // 看门狗先挂上再连：connect 原生层挂住不返回也不回调时，
        // 到点判死走收尾+退避重连，不让这条占着代次门整场静默。
        // 排不进去（实例已销毁、重连池已关）就不挂，通道照常跑
        statusWatchdogFuture?.cancel(false)
        statusWatchdogFuture = runCatching {
            statusReconnectExecutor.schedule(
                { onStatusConnectTimeout(token) },
                STATUS_CONNECT_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
        }.getOrNull()
        Thread({
            try {
                val options = CommandClientOptions().apply {
                    addCommand(Libbox.CommandStatus)
                    addCommand(Libbox.CommandConnections)
                    addCommand(Libbox.CommandLog)
                    // 节点池实际切到哪个备胎，靠组订阅报回来
                    addCommand(Libbox.CommandGroup)
                    statusInterval = STATUS_INTERVAL_NANOS
                }
                val client = Libbox.newCommandClient(StatusHandler(token), options)
                // 与 stopStatusClient 同锁：要么先登记上、停的时候
                // 拿得到它去断；要么令牌已作废、根本不连。不能出现
                // 停已路过、这边才把引用塞回去的孤儿订阅
                val registered = synchronized(statusLock) {
                    if (statusGate.isCurrent(token)) {
                        statusClient = client
                        true
                    } else {
                        false
                    }
                }
                if (!registered) {
                    disconnectStatusAsync(client)
                    return@Thread
                }
                connectSubscription({ client.connect() }, { onStatusEnded(token) })
            } catch (_: Exception) {
                // 先收尾再断：disconnect 若在原生层挂住，
                // 不能堵着重连排不上
                onStatusEnded(token)
            }
        }, "anyfree-status").apply { isDaemon = true }.start()
    }

    private fun stopStatusClient() {
        statusWanted = false
        sleep = SplitSleep()
        exitRecovery.reset()
        dnsWatch = null
        trafficWatch = null
        webReply = false
        latestExit = null
        exitBackoff.clear()
        exitLease = null
        cancelExitCheck()
        poolRetest.cancel()
        statusRecovery.stop()
        statusWatchdogFuture?.cancel(false)
        statusWatchdogFuture = null
        // 先作废令牌再断：断开触发的回调晚到时已是旧令牌，
        // 不会清新订阅、也不会误触发重连。与登记同锁，见上
        val client = synchronized(statusLock) {
            statusGate.stop()?.let { statusConnectGuard.clear(it) }
            val current = statusClient
            statusClient = null
            current
        }
        // 断开挪后台：原生 disconnect 挂住不许堵停通道的收尾
        if (client != null) disconnectStatusAsync(client)
    }

    /**
     * 看门狗到点还没连上：判死这条订阅，走正常收尾排退避重连，
     * 再后台断旧 client。旧 connect 之后真连上也是旧令牌，
     * 回调被门挡下；它若永远挂着，挂的只是一条守护线程，
     * 不再占着代次门让流量/抓包整场静默。
     */
    private fun onStatusConnectTimeout(token: Long) {
        if (!statusConnectGuard.claimTimeout(token)) return
        onStatusEnded(token)
    }

    private fun watchStatusPulse(token: Long) {
        synchronized(statusLock) {
            if (!statusGate.isCurrent(token) || !statusWanted || destroyed) return
            val remaining = statusConnectGuard.remainingOrClaim(token, SystemClock.uptimeMillis()) ?: return
            statusWatchdogFuture?.cancel(false)
            if (remaining > 0L) {
                statusWatchdogFuture = runCatching {
                    statusReconnectExecutor.schedule({ watchStatusPulse(token) }, remaining, java.util.concurrent.TimeUnit.MILLISECONDS)
                }.getOrNull()
                return
            }
        }
        onStatusEnded(token)
    }

    private fun disconnectStatusAsync(client: CommandClient) {
        Thread({
            runCatching { client.disconnect() }
        }, "anyfree-status-disconnect").apply { isDaemon = true }.start()
    }

    /**
     * 一条订阅结束了。是当前订阅才清引用、清旧流量并在通道还
     * 在跑时带退避重连（内核重载断订阅后不用等下次启动，流量/
     * 抓包/实际节点不整场静默失效）；旧订阅晚到什么都不碰。
     */
    private fun onStatusEnded(token: Long) {
        val ended = synchronized(statusLock) {
            if (!statusGate.finish(token)) return
            statusConnectGuard.clear(token)
            statusWatchdogFuture?.cancel(false)
            statusWatchdogFuture = null
            statusClient.also { statusClient = null }
        }
        ended?.let { disconnectStatusAsync(it) }
        executeOnEngine {
            if (!exitLive() || !statusGate.awaitingRetry(token)) return@executeOnEngine
            SingBoxEngine.setTraffic(null)
            cancelExitCheck()
            poolRetest.cancel()
            latestExit = null
            publishExit(ExitPhase.DISCONNECTED)
            statusRecovery.lost {
                if (statusGate.awaitingRetry(token)) startStatusClient()
            }
        }
    }

    /**
     * 每条订阅一个 handler、带着自己的令牌：回调先验令牌，
     * 旧订阅的流量/连接事件不许喂进新订阅的账（会翻倍计数）。
     */
    private inner class StatusHandler(
        private val token: Long
    ) : CommandClientHandler {
        override fun writeStatus(message: StatusMessage) {
            val uptime = SystemClock.uptimeMillis()
            synchronized(statusLock) {
                if (!statusGate.isCurrent(token) || !statusWanted || destroyed ||
                    !statusConnectGuard.pulse(token, uptime, SystemClock.elapsedRealtime())) return
                handleStatus(message)
            }
            if (statusRecovery.recovering) executeOnEngine {
                if (statusGate.isCurrent(token) && exitLive()) statusRecovery.pulse(uptime)
            }
            if (sleep.needsSync(SystemClock.elapsedRealtime())) executeOnEngine {
                val owner = ownedGeneration ?: return@executeOnEngine
                if (statusGate.isCurrent(token) && exitLive() && SingBoxEngine.isCurrentGeneration(owner) &&
                    sleep.needsSync(SystemClock.elapsedRealtime())) reconcileSleep(owner)
            }
            exitRecovery.due(SystemClock.elapsedRealtime())?.let { retry ->
                executeOnEngine { checkExitRetry(retry, token) }
            }
            val watch = trafficWatch
            watch?.tick(SystemClock.elapsedRealtime())?.let { state ->
                executeOnEngine {
                    if (watch !== trafficWatch || !statusGate.isCurrent(token) || !exitLive() ||
                        lastReportedInterface?.canCheckExit != true) return@executeOnEngine
                    webReply = state == ExitTrafficWatch.State.REPLIED
                    if (state != ExitTrafficWatch.State.WAITING) {
                        exitBackoff.update(watch.index, webReply, SystemClock.elapsedRealtime(), ExitPhase.TRAFFIC_STALLED)
                    }
                    latestExit?.let { applyExit(it, token) }
                }
            }
            val lease = exitLease ?: return
            if (SystemClock.elapsedRealtime() >= lease.expiresAtMs) executeOnEngine {
                if (lease !== exitLease || !statusGate.isCurrent(token) || !exitLive()) return@executeOnEngine
                val remaining = lease.remaining(SystemClock.elapsedRealtime())
                exitLease = remaining
                if (remaining == null) publishExit(ExitPhase.IDLE)
                else publishExit(ExitPhase.VERIFIED, remaining.decision)
            }
        }

        override fun connected() {
            // 与看门狗竞态只许一边赢：已被判死的迟到 connected
            // 不重置退避、不取消（可能已是新订阅的）看门狗
            if (statusGate.isCurrent(token) &&
                statusConnectGuard.markConnected(token, SystemClock.uptimeMillis(), SystemClock.elapsedRealtime())
            ) {
                watchStatusPulse(token)
                executeOnEngine {
                    if (statusGate.isCurrent(token) && exitLive() && SingBoxEngine.exit.value.phase == ExitPhase.DISCONNECTED) {
                        startExitCheck(fresh = true)
                    }
                }
            }
        }

        override fun disconnected(message: String) = onStatusEnded(token)

        override fun setDefaultLogLevel(level: Int) = Unit
        private val dns = SplitDnsCapture()
        override fun clearLogs() = dns.reset()
        override fun writeLogs(messageList: LogIterator) {
            if (!dns.liveBatch() || !statusGate.isCurrent(token)) return
            var watchDemand = exitDueOnDemand()
            val watch = dnsWatch
            val elapsed = SystemClock.elapsedRealtime()
            fun nextLine(): String {
                val line = messageList.next().message.orEmpty()
                if (watch != null) watch.observe(line, elapsed)?.let { recovered ->
                    executeOnEngine {
                        if (watch !== dnsWatch || !statusGate.isCurrent(token) || !exitLive() ||
                            lastReportedInterface?.canCheckExit != true) return@executeOnEngine
                        exitBackoff.update(watch.index, recovered, SystemClock.elapsedRealtime())
                        latestExit?.let { applyExit(it, token) }
                    }
                }
                if (watchDemand && "] dns: match[" in line && "(dns-remote" in line) {
                    watchDemand = false
                    refreshOnDemand(token)
                }
                return line
            }
            val session = EnginePrefs.recordingSession.get()
            dns.beginSession(session)
            if (!EnginePrefs.captureEnabled(this@SingBoxVpnService)) {
                var blocked = 0
                runCatching {
                    while (messageList.hasNext()) {
                        if (dns.blockedWithoutRecording(nextLine())) blocked++
                    }
                }
                if (blocked > 0 && statusGate.isCurrent(token)) {
                    TunnelState.recordCounts(blocked, blocked)
                    BlockStats.recordCount(this@SingBoxVpnService, blocked)
                }
                return
            }
            val entries = mutableListOf<CaptureEntry>()
            val now = System.currentTimeMillis()
            runCatching {
                while (messageList.hasNext()) {
                    dns.consume(nextLine(), now)?.let(entries::add)
                }
            }
            if (entries.isEmpty() || !statusGate.isCurrent(token) || session != EnginePrefs.recordingSession.get() ||
                !EnginePrefs.captureEnabled(this@SingBoxVpnService)) return
            TunnelState.addEntries(entries)
            BlockStats.recordCount(this@SingBoxVpnService, entries.count { it.result == CaptureResult.BLOCKED })
        }

        override fun writeGroups(message: OutboundGroupIterator) {
            if (statusGate.isCurrent(token)) handleGroups(message, token)
        }

        override fun writeOutbounds(message: OutboundGroupItemIterator) = Unit

        override fun writeConnectionEvents(events: ConnectionEvents) {
            if (statusGate.isCurrent(token)) handleConnectionEvents(events, token)
        }

        override fun initializeClashMode(
            modeList: StringIterator, currentMode: String
        ) = Unit

        override fun updateClashMode(newMode: String) = Unit
    }

    private fun handleStatus(message: StatusMessage) {
        if (!message.trafficAvailable) return
        SingBoxEngine.setTraffic(
            EngineTraffic(
                downBytes = message.downlinkTotal,
                upBytes = message.uplinkTotal
            )
        )
    }

    private fun handleGroups(message: OutboundGroupIterator, token: Long) {
        val link = lastReportedInterface
        runCatching {
            while (message.hasNext()) {
                val group = message.next()
                if (group.tag != SingBoxEngine.exitGroup) continue
                val items = group.getItems()
                val samples = buildList {
                    while (items.hasNext()) {
                        val item = items.next()
                        add(ExitSample(item.tag.orEmpty(), item.getURLTestTime(), item.getURLTestDelay()))
                    }
                }
                val snapshot = ExitSnapshot(group.tag.orEmpty(), group.selected.orEmpty(), samples)
                executeOnEngine {
                    if (statusGate.isCurrent(token) && exitLive() &&
                        link?.canCheckExit == true && link.samePath(lastReportedInterface)) applyExit(snapshot, token)
                }
                return
            }
        }
    }

    private fun publishExit(phase: ExitPhase, decision: ExitDecision? = null) {
        if (phase != ExitPhase.CHECKING && phase != ExitPhase.RETRYING && phase != ExitPhase.STANDBY) wakePath = null
        if (phase != ExitPhase.VERIFIED) exitLease = null
        if (phase != ExitPhase.VERIFIED && !phase.stalled) {
            dnsWatch = null
            trafficWatch = null
            webReply = false
        }
        val retry = exitRecovery.update(phase, lastReportedInterface, SystemClock.elapsedRealtime())
        if (SingBoxEngine.setExit(phase, decision, webReply, retry)) updateNotice(SingBoxEngine.runningName.value)
    }

    private fun sleepPolicy(): SleepPolicy = runCatching {
        val power = getSystemService(PowerManager::class.java) ?: return SleepPolicy.UNKNOWN
        val open = idleWindowOpen(power.isDeviceIdleMode, Build.VERSION.SDK_INT >= 33 && power.isDeviceLightIdleMode)
        val interactive = power.isInteractive
        val policy = if (!interactive && Build.VERSION.SDK_INT >= 33) KeepAlive.standby(this) else StandbyPolicy.OFF
        SleepPolicy.from(!open, interactive, !open && power.isIgnoringBatteryOptimizations(packageName), policy)
    }.getOrDefault(SleepPolicy.UNKNOWN)

    private fun networkWindowOpen() = !sleep.deferred && sleepPolicy().allowAutomatic

    private fun syncPower(): SleepPolicy {
        val policy = sleepPolicy()
        val wasDeferred = sleep.deferred
        sleep.sync(policy, SystemClock.elapsedRealtime()) { pause ->
            val server = checkNotNull(commandServer)
            if (pause) server.pause() else server.wake()
        }
        if (!wasDeferred && sleep.deferred) {
            latestExit = null
            dnsWatch = null
            trafficWatch = null
            webReply = false
            val phase = SingBoxEngine.exit.value.phase
            if (phase != ExitPhase.NO_REPLY) poolRetest.cancel()
            if (phase == ExitPhase.CHECKING || phase == ExitPhase.RETRYING || phase.stalled) {
                cancelExitCheck()
                publishExit(ExitPhase.STANDBY)
            }
        }
        return policy
    }

    private fun checkExitRetry(ticket: ExitRetry, token: Long) {
        val owner = ownedGeneration ?: return
        fun live() = exitLive() && statusGate.isCurrent(token) && owner == ownedGeneration &&
            SingBoxEngine.isCurrentGeneration(owner) && SingBoxEngine.exit.value.phase == ExitPhase.NO_REPLY
        if (!live() || !exitRecovery.begin(ticket, SystemClock.elapsedRealtime(), ::networkWindowOpen)) return
        NetworkWatch.recheck { best ->
            executeOnEngine {
                val link = lastReportedInterface
                val client = statusClient
                val group = SingBoxEngine.exitGroup
                if (ticket !== exitRecovery.pending) return@executeOnEngine
                if (!live() || client == null || group.isEmpty() || link == null || best == null || !best.isValidated ||
                    !best.isNotMetered || !link.canRefreshAfterSleep(best.value.networkHandle)) {
                    exitRecovery.claim(ticket, link, false, SystemClock.elapsedRealtime())
                    return@executeOnEngine
                }
                val dispatch = ExitDispatch(ticket, link, System.currentTimeMillis() / 1000)
                poolRetest.schedule {
                    fun finish(sent: Boolean) = executeOnEngine {
                        val now = SystemClock.elapsedRealtime()
                        if (exitRecovery.claim(ticket, lastReportedInterface, sent && live() && !sleep.deferred, now)) {
                            checkedAtMs = now
                            exitSinceSec = dispatch.sinceSec
                            publishExit(ExitPhase.CHECKING)
                            armExitDeadline(retry = false)
                        }
                    }
                    val sent = dispatch.send(exitRecovery.pending, lastReportedInterface, {
                        live() && client === statusClient && NetworkWatch.validated && networkWindowOpen()
                    }) {
                        finish(true)
                        runCatching { client.urlTest(group) }
                    }
                    if (!sent) finish(false)
                }
            }
        }
    }

    private fun exitLive() = !destroyed && statusWanted && coreRunning && ownedGeneration != null &&
        SingBoxEngine.primaryFileName != null

    private fun exitDueOnDemand() = needsExitOnDemand(SingBoxEngine.exit.value.phase,
        SystemClock.elapsedRealtime() - checkedAtMs)

    private fun refreshOnDemand(token: Long) = executeOnEngine {
        if (statusGate.isCurrent(token) && exitLive() && exitDueOnDemand() && lastReportedInterface?.canCheckExit == true) {
            startExitCheck(fresh = true)
        }
    }

    private fun applyExit(snapshot: ExitSnapshot, token: Long) {
        if (sleep.deferred || SingBoxEngine.exit.value.phase == ExitPhase.STANDBY) return
        val nowSec = System.currentTimeMillis() / 1000
        val raw = snapshot.decide(SingBoxEngine.poolFileNames.size, exitSinceSec, nowSec) ?: return
        latestExit = snapshot
        val elapsed = SystemClock.elapsedRealtime()
        val decision = exitBackoff.route(raw, elapsed)
        if (raw.active != null && (dnsWatch?.index != raw.active ||
                (decision.active != null && SingBoxEngine.exit.value.phase.stalled))) {
            dnsWatch = ExitDnsWatch(raw.active)
        }
        if (raw.active != null && trafficWatch?.index != raw.active) {
            trafficWatch = ExitTrafficWatch(raw.active)
            webReply = false
        }
        if (decision.active != null) {
            cancelExitCheck()
            exitLease = snapshot.lease(decision, nowSec, elapsed)
            val sampleSec = snapshot.samples[decision.active].timeSec
            checkedAtMs = elapsed - (nowSec - sampleSec) * 1000
            val report = SingBoxEngine.wakeReport.value
            if (report != null && report.verifiedMs == null) {
                val updated = report.verified(elapsed, sampleSec)
                if (updated !== report) {
                    sleep.checked()
                    ownedGeneration?.let { SingBoxEngine.reportWake(it, updated) }
                }
            }
            publishExit(ExitPhase.VERIFIED, decision)
            if (!splitConfirmed) {
                splitConfirmed = true
                if (returningFromDirect) AutoOptimize.history.record(RecoveryKind.SPLIT_BACK)
                returningFromDirect = false
                AutoOptimize.onSplitConnected(SingBoxEngine.currentGeneration())
            }
        } else if (raw.active != null) {
            val cause = exitBackoff.reason(raw.active) ?: return
            if (SingBoxEngine.exit.value.phase != cause) {
                cancelExitCheck()
                checkedAtMs = elapsed
                publishExit(cause)
                if (decision.switchTo == null) schedulePoolTest()
            }
        } else if (SingBoxEngine.exit.value.phase == ExitPhase.VERIFIED ||
            SingBoxEngine.exit.value.phase.stalled ||
            (decision.switchTo != null && exitDeadline == null)) {
            publishExit(ExitPhase.CHECKING)
            armExitDeadline(retry = true)
            if (decision.switchTo == null) schedulePoolTest()
        }
        decision.switchTo?.let { index ->
            val client = statusClient ?: return
            runCatching { client.selectOutbound("vpn-auto", "wg-$index") }
                .onFailure { if (decision.active == null) onStatusEnded(token) }
        }
    }

    private fun cancelExitCheck() {
        exitRound++
        exitDeadline?.cancel(false)
        exitDeadline = null
    }

    private fun startExitCheck(fresh: Boolean, retry: Boolean = true, wakeLink: PhysicalLink? = null) {
        cancelExitCheck()
        poolRetest.cancel()
        wakePath = wakeLink
        val policy = syncPower()
        if (lastReportedInterface?.canCheckExit != true) {
            publishExit(ExitPhase.OFFLINE)
            return
        }
        if (sleep.deferred) {
            publishExit(ExitPhase.STANDBY)
            return
        }
        if (wakeLink != null && !policy.permitsWakeProbe(wakeLink, lastReportedInterface, NetworkWatch.validated)) {
            publishExit(ExitPhase.IDLE)
            return
        }
        sleep.checked()
        checkedAtMs = SystemClock.elapsedRealtime()
        if (fresh) {
            exitSinceSec = System.currentTimeMillis() / 1000 + 1
            if (!statusConnectGuard.isConnected()) {
                publishExit(ExitPhase.DISCONNECTED)
                return
            }
        }
        publishExit(ExitPhase.CHECKING)
        armExitDeadline(retry)
        if (fresh) schedulePoolTest()
    }

    private fun armExitDeadline(retry: Boolean) {
        cancelExitCheck()
        val round = exitRound
        exitDeadline = runCatching {
            statusReconnectExecutor.schedule({
                executeOnEngine {
                    if (round != exitRound || !exitLive()) return@executeOnEngine
                    val policy = syncPower()
                    if (round != exitRound || sleep.deferred) return@executeOnEngine
                    exitDeadline = null
                    val wakeLink = wakePath
                    when {
                        lastReportedInterface?.canCheckExit != true -> publishExit(ExitPhase.OFFLINE)
                        statusClient == null -> publishExit(ExitPhase.DISCONNECTED)
                        wakeLink != null && !policy.permitsWakeProbe(wakeLink, lastReportedInterface, NetworkWatch.validated) ->
                            publishExit(ExitPhase.IDLE)
                        retry -> {
                            publishExit(ExitPhase.RETRYING)
                            armExitDeadline(retry = false)
                            schedulePoolTest()
                        }
                        else -> publishExit(ExitPhase.NO_REPLY)
                    }
                }
            }, 17, java.util.concurrent.TimeUnit.SECONDS)
        }.getOrNull()
    }
    private fun handleConnectionEvents(events: ConnectionEvents, token: Long) {
        // 全开抓包：NEW（type=0）记一条并认应用，UPDATE/CLOSED（1/2）
        // 把流量增量记回那条；reset 首帧是已有连接快照，只登记去重
        // 不记不计数，免得重连订阅翻倍
        val snapshot = runCatching { events.reset }.getOrDefault(false)
        val watch = if (snapshot) null else trafficWatch
        val elapsed = SystemClock.elapsedRealtime()
        // 一次回调带几十条事件：流量增量/今日分流/拦截数/新记录先
        // 汇总，整批各更新一次状态流。原先逐条扫表拷贝+发流，抓包页
        // 挂着时每秒几十次全表重组，息屏后台也白耗电。汇总在
        // finally 里落：中途一条事件坏了，已汇总的不丢。
        val trafficDeltas = LinkedHashMap<String, Pair<Long, Long>>()
        val closedIds = HashSet<String>()
        var directBytes = 0L
        var vpnBytes = 0L
        var vpnDownlink = false
        var newVpnConnection = false
        var blockedInBatch = 0
        // 抓包开关整批只读一次：关着只计数，不造记录、不逐条查应用名
        // （PackageManager 查询），计数口径与开着时一致
        val session = EnginePrefs.recordingSession.get()
        val capture = EnginePrefs.captureEnabled(this)
        var countedOnly = 0
        val newEntries = mutableListOf<CaptureEntry>()
        try {
        runCatching {
            val iterator = events.iterator()
            while (iterator.hasNext()) {
                val event = iterator.next()
                if (event.type == 1 || event.type == 2) {
                    if (!snapshot) {
                        val connId = event.id.orEmpty()
                        val totals = if (event.type == 2) event.connection else null
                        if (event.type == 2 && connId.isNotEmpty()) closedIds += connId
                        val (down, up) = connActions.traffic(connId, event.downlinkDelta, event.uplinkDelta,
                            totals?.downlinkTotal, totals?.uplinkTotal)
                        watch?.progress(connId, down, event.type == 2, elapsed)
                        if (connId.isNotEmpty() && (down > 0 || up > 0)) {
                            val prev = trafficDeltas[connId]
                            trafficDeltas[connId] =
                                (prev?.first ?: 0L) + down to
                                    (prev?.second ?: 0L) + up
                        }
                        // 今日分流：增量记到这条连接的出站一边
                        when (connActions.actionFor(
                            connId, closed = event.type == 2
                        )) {
                            "直连" -> directBytes += down + up
                            "VPN" -> {
                                vpnBytes += down + up
                                if (down > 0) vpnDownlink = true
                            }
                        }
                    } else if (event.type == 2) {
                        connActions.actionFor(event.id.orEmpty(), closed = true)
                    }
                    continue
                }
                if (event.type != 0) continue
                val connection = event.connection
                // 动作只判一次：登记分流、计数、造记录共用，不重复判
                val action = if (connection == null) null else singBoxCaptureAction(
                    connection.outbound.orEmpty(),
                    connection.outboundType.orEmpty(),
                    connection.rule.orEmpty()
                )
                // 快照连接也登记动作：存量不算，之后的增量是新流量要算
                if (connection == null || action == null) continue
                val connId = event.id.orEmpty()
                val fresh = seenConnections.mark(connId)
                if (!fresh && !snapshot) continue
                val down = connection.downlinkTotal.coerceAtLeast(0)
                val up = connection.uplinkTotal.coerceAtLeast(0)
                connActions.register(connId, action, down, up)
                if (snapshot) continue
                when (action) {
                    "直连" -> directBytes += down + up
                    "VPN" -> {
                        watch?.opened(connId, connection.outbound.orEmpty(), connection.network.orEmpty(),
                            connection.protocol.orEmpty(), connection.destination.orEmpty(), connection.domain.orEmpty(), down, elapsed)
                        newVpnConnection = true
                        if (down > 0) vpnDownlink = true
                        vpnBytes += down + up
                    }
                }
                if (!capture) {
                    if (singBoxCaptureCountable(
                            action,
                            connection.domain.orEmpty(),
                            connection.destination.orEmpty()
                        )
                    ) {
                        countedOnly++
                        if (action == "已拦截") blockedInBatch++
                    }
                    continue
                }
                val entry = singBoxCaptureEntry(
                    timeMs = System.currentTimeMillis(),
                    domain = connection.domain.orEmpty(),
                    destination = connection.destination.orEmpty(),
                    network = connection.network.orEmpty(),
                    protocol = connection.protocol.orEmpty(),
                    outbound = connection.outbound.orEmpty(),
                    outboundType = connection.outboundType.orEmpty(),
                    rule = connection.rule.orEmpty(),
                    app = captureAppLabel(connection),
                    connId = connId,
                    downBytes = down,
                    upBytes = up
                ) ?: continue
                if (entry.action == "已拦截") blockedInBatch++
                newEntries += entry
            }
        }
        } finally {
            if (vpnDownlink) recordWakeDownlink(token, elapsed)
            if ((newVpnConnection || vpnBytes > 0) && exitDueOnDemand()) refreshOnDemand(token)
            // 新记录先入表，同批的流量增量才找得到它；
            // 抓包关着的那批只把计数补上，不造记录
            if (newEntries.isNotEmpty()) {
                TunnelState.addEntries(newEntries, session == EnginePrefs.recordingSession.get() && EnginePrefs.captureEnabled(this))
            }
            if (countedOnly > 0) {
                TunnelState.recordCounts(countedOnly, blockedInBatch)
            }
            TunnelState.addTrafficBatch(trafficDeltas, closedIds)
            TrafficSplitStats.recordBatch(this, directBytes, vpnBytes)
            BlockStats.recordCount(this, blockedInBatch)
        }
    }

    private fun recordWakeDownlink(token: Long, elapsed: Long) {
        val report = SingBoxEngine.wakeReport.value ?: return
        if (report.downlinkMs != null || !report.observing(elapsed)) return
        executeOnEngine {
            val owner = ownedGeneration ?: return@executeOnEngine
            if (!statusGate.isCurrent(token) || !exitLive()) return@executeOnEngine
            val current = SingBoxEngine.wakeReport.value ?: return@executeOnEngine
            if (current.awakeAt == report.awakeAt) SingBoxEngine.reportWake(owner, current.downlink(elapsed))
        }
    }

    /**
     * 连接是哪个应用发的：processInfo 的包名换成应用名。
     * 认不出（系统进程、包已卸载）留空，界面就不显示，不编。
     */
    private fun captureAppLabel(
        connection: io.nekohasekai.libbox.Connection
    ): String = runCatching {
        val info = connection.processInfo ?: return ""
        var pkg = ""
        val packages = info.packageNames()
        while (packages.hasNext()) {
            val name = packages.next()
            if (name.isNotBlank()) { pkg = name; break }
        }
        if (pkg.isEmpty()) pkg = info.userName.orEmpty()
        if (pkg.isEmpty() || pkg == packageName) return ""
        appLabelCache[pkg]?.let { return it }
        val label = runCatching {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(pkg, 0)
            ).toString()
        }.getOrDefault(pkg)
        // 有界：包名量级虽小，24 小时保活也不许只涨不清；满了整清重记，
        // 代价只是下次多查一次 PackageManager。
        if (appLabelCache.size >= 512) appLabelCache.clear()
        appLabelCache[pkg] = label
        label
    }.getOrDefault("")

    // ---- PlatformInterface ----

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        check(protect(fd)) { "android: socket protection failed" }
    }

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing vpn permission")
        val builder = Builder()
            .setSession("AnyFREE：WLAN")
            .setMtu(options.mtu)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // false 是继承底层网络计流量：WiFi 不计、户外流量照计
            builder.setMetered(false)
        }
        // 系统 VPN 设置里点这个连接能打开 app
        builder.setConfigureIntent(
            PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE
            )
        )
        val inet4Address = options.inet4Address.toPrefixList()
        val inet6Address = options.inet6Address.toPrefixList()
        inet4Address.forEach { builder.addAddress(it.address(), it.prefix()) }
        inet6Address.forEach { builder.addAddress(it.address(), it.prefix()) }
        if (options.autoRoute) {
            if (options.dnsMode.value != Libbox.DNSModeDisabled) {
                options.dnsServerAddress.forEachString { builder.addDnsServer(it) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val route4 = options.inet4RouteAddress.toPrefixList()
                if (route4.isNotEmpty()) {
                    route4.forEach { builder.addRoute(it.toIpPrefix()) }
                } else if (inet4Address.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                val route6 = options.inet6RouteAddress.toPrefixList()
                if (route6.isNotEmpty()) {
                    route6.forEach { builder.addRoute(it.toIpPrefix()) }
                } else if (inet6Address.isNotEmpty()) {
                    builder.addRoute("::", 0)
                }
                options.inet4RouteExcludeAddress.forEachPrefix {
                    builder.excludeRoute(it.toIpPrefix())
                }
                options.inet6RouteExcludeAddress.forEachPrefix {
                    builder.excludeRoute(it.toIpPrefix())
                }
            } else {
                options.inet4RouteRange.forEachPrefix {
                    builder.addRoute(it.address(), it.prefix())
                }
                options.inet6RouteRange.forEachPrefix {
                    builder.addRoute(it.address(), it.prefix())
                }
            }
            options.includePackage.forEachString { pkg ->
                runCatching { builder.addAllowedApplication(pkg) }
            }
            options.excludePackage.forEachString { pkg ->
                runCatching { builder.addDisallowedApplication(pkg) }
            }
            // 双保险：自己永不进通道
            runCatching { builder.addDisallowedApplication(packageName) }
        }
        val pfd = builder.establish()
            ?: error("android: the application is not prepared or is revoked")
        runCatching { tunFd?.close() }
        tunFd = pfd
        return pfd.fd
    }

    @Synchronized
    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        stopInterfaceMonitor()
        if (destroyed) return
        interfaceListener = listener
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        stopInterfaceWatch = NetworkWatch.observeInterface { best ->
            executeOnEngine {
                if (!destroyed && interfaceListener === listener) reportDefaultInterface(listener, best)
            }
        }
        reportDefaultInterface(listener, pickUnderlying(underlyingCandidates(connectivity)))
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) = stopInterfaceMonitor()

    @Synchronized
    private fun stopInterfaceMonitor() {
        stopInterfaceWatch?.invoke()
        stopInterfaceWatch = null
        interfaceListener = null
        interfaceLookup.cancel()
        lastReportedInterface = null
        continuity = InterfaceContinuity()
    }

    private fun schedulePoolTest() {
        val link = lastReportedInterface?.takeIf { it.canCheckExit } ?: return
        val round = exitRound
        val wakeLink = wakePath
        val owner = ownedGeneration ?: return
        val client = statusClient ?: return
        val group = SingBoxEngine.exitGroup.takeIf { it.isNotEmpty() } ?: return
        fun live() = round == exitRound && exitLive() && owner == ownedGeneration &&
            SingBoxEngine.isCurrentGeneration(owner) && client === statusClient && link.samePath(lastReportedInterface)
        poolRetest.schedule {
            if (!live() || sleep.deferred) return@schedule
            val policy = sleepPolicy()
            if (!live()) return@schedule
            if (policy.deferChecks || wakeLink != null &&
                !policy.permitsWakeProbe(wakeLink, lastReportedInterface, NetworkWatch.validated)) {
                executeOnEngine {
                    if (!live()) return@executeOnEngine
                    syncPower()
                    if (!sleep.deferred && wakeLink != null) {
                        cancelExitCheck()
                        publishExit(ExitPhase.IDLE)
                    }
                }
                return@schedule
            }
            runCatching { client.urlTest(group) }
        }
    }

    private fun reportDefaultInterface(listener: InterfaceUpdateListener, best: UnderlyingCandidate<Network>?) {
        val properties = best?.properties
        val name = properties?.interfaceName
        val index = name?.let {
            runCatching { NetworkInterface.getByName(it).index }.getOrDefault(-1)
        } ?: -1
        val reported = if (name != null && index >= 0) name else ""
        val previous = lastReportedInterface
        val current = PhysicalLink(best?.value?.networkHandle ?: 0L, reported, index,
            best?.isNotMetered == false, best?.isValidated == true, best?.permitsExit == true)
        val waiting = interfaceLookup.waiting(current) {
            if (!destroyed && interfaceListener === listener && ownedGeneration != null) NetworkWatch.recheck {}
        }
        if (waiting && previous?.handle == current.handle && previous.canCheckExit) return
        val route = SocketRoute.from(properties?.linkAddresses.orEmpty().map { it.address },
            properties?.routes.orEmpty().filter { it.isDefaultRoute }.mapNotNull { it.gateway })
        val update = continuity.update(current, route)
        val link = update.link
        if (link == previous) return
        lastReportedInterface = link
        if (!link.samePath(previous)) {
            latestExit = null
            exitBackoff.clear()
        }
        if (update.report) {
            listener.updateDefaultInterface(reported, index, link.metered, false)
        }
        val server = commandServer
        if (update.reset && server != null && exitLive() && interfaceListener === listener) {
            val result = runCatching { server.resetNetwork() }
            AutoOptimize.history.record(if (result.isSuccess) RecoveryKind.PATH_REBOUND else RecoveryKind.PATH_RESET_FAILED)
        }
        if (coreRunning && statusWanted && link.restartExitCheck(previous, SingBoxEngine.exit.value.phase)) {
            startExitCheck(fresh = true)
        } else if (exitLive() && SingBoxEngine.exit.value.phase == ExitPhase.NO_REPLY) {
            publishExit(ExitPhase.NO_REPLY)
        }
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val result = mutableListOf<LibboxNetworkInterface>()
        if (connectivity != null) {
            val javaInterfaces = runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
            }.getOrDefault(emptyList())
            for (network in connectivity.allNetworks) {
                val link = connectivity.getLinkProperties(network) ?: continue
                val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
                val name = link.interfaceName ?: continue
                val javaInterface = javaInterfaces.find { it.name == name } ?: continue
                var flags = 0
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    flags = flags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                }
                if (javaInterface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
                if (javaInterface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
                if (runCatching { javaInterface.supportsMulticast() }.getOrDefault(false)) {
                    flags = flags or OsConstants.IFF_MULTICAST
                }
                result += LibboxNetworkInterface().apply {
                    index = javaInterface.index
                    mtu = runCatching { javaInterface.mtu }.getOrDefault(0)
                    this.name = name
                    addresses = stringIterator(
                        javaInterface.interfaceAddresses.mapNotNull {
                            interfacePrefix(it.address, it.networkPrefixLength.toInt())
                        }
                    )
                    this.flags = flags
                    type = when {
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                            Libbox.InterfaceTypeWIFI
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                            Libbox.InterfaceTypeCellular
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                            Libbox.InterfaceTypeEthernet
                        else -> Libbox.InterfaceTypeOther
                    }
                    dnsServer = stringIterator(link.dnsServers.mapNotNull { it.hostAddress })
                    gateway = stringIterator(
                        link.routes.filter { it.destination.prefixLength == 0 }
                            .mapNotNull { it.gateway }
                            .filterNot { it.isAnyLocalAddress }
                            .mapNotNull { it.hostAddress }
                    )
                    metered = !capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                    )
                }
            }
        }
        val iterator = result.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): LibboxNetworkInterface = iterator.next()
        }
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) error("不支持")
        val connectivity = getSystemService(ConnectivityManager::class.java)
            ?: error("不支持")
        val uid = connectivity.getConnectionOwnerUid(
            ipProtocol,
            java.net.InetSocketAddress(sourceAddress, sourcePort),
            java.net.InetSocketAddress(destinationAddress, destinationPort)
        )
        if (uid == android.os.Process.INVALID_UID) error("找不到连接所属")
        val packages = runCatching {
            packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        return ConnectionOwner().apply {
            userId = uid
            userName = packages.firstOrNull().orEmpty()
            processPath = ""
            setAndroidPackageNames(stringIterator(packages))
        }
    }

    override fun readWIFIState(): WIFIState {
        val wifiManager = applicationContext
            .getSystemService(android.net.wifi.WifiManager::class.java)
        @Suppress("DEPRECATION")
        val info = wifiManager?.connectionInfo ?: return WIFIState("", "")
        var ssid = info.ssid.orEmpty()
        if (ssid == "<unknown ssid>") return WIFIState("", "")
        if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length >= 2) {
            ssid = ssid.substring(1, ssid.length - 1)
        }
        return WIFIState(ssid, info.bssid.orEmpty())
    }

    // DNS 已在配置里写死直连/国际两条，不用系统本地解析器
    override fun localDNSTransport(): LocalDNSTransport? = null

    override fun underNetworkExtension(): Boolean = false
    override fun underAppStore(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun clearDNSCache() = Unit
    override fun registerMyInterface(name: String) = Unit
    override fun tailscaleHostname(): String = ""
    override fun usePlatformBridge(): Boolean = false
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell(): Unit = error("不支持")
    override fun lookupSFTPServer(): String = error("不支持")
    override fun readSystemSSHHostKey(): String = error("不支持")
    override fun lookupUser(username: String): PlatformUser = error("不支持")
    override fun createBridge(options: BridgeOptions): BridgeSession = error("不支持")
    override fun startNeighborMonitor(listener: NeighborUpdateListener) = Unit
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) = Unit
    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: StringIterator,
        term: String,
        rows: Int,
        cols: Int
    ): ShellSession = error("不支持")

    override fun sendNotification(notification: LibboxNotification) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(manager)
        val built = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(notification.title.ifBlank { "AnyFREE：WLAN" })
            .setContentText(notification.body)
            .setSmallIcon(R.drawable.ic_tile_optimize)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(notification.typeID + 100, built) }
    }

    override fun cancelNotification(identifier: String, typeID: Int) {
        getSystemService(NotificationManager::class.java)?.cancel(typeID + 100)
    }

    // ---- 通知 ----

    private fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "全开通道", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotice(configName: String, restoring: Boolean = false): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, SingBoxVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val text = when {
            restoring -> "正在恢复连接…"
            SingBoxEngine.exit.value.phase != ExitPhase.VERIFIED -> SingBoxEngine.exit.value.phase.title
            configName.isNotBlank() -> "智能分流 · $configName"
            else -> "智能分流"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AnyFREE：WLAN")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_tile_optimize)
            .setContentIntent(openIntent)
            .apply { if (!restoring) addAction(Notification.Action.Builder(null, "关闭", stopIntent).build()) }
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    /** 实际节点变了（切备胎/切回）时通知跟着换名。 */
    private fun updateNotice(configName: String) {
        if (SingBoxEngine.status.value != EngineStatus.RUNNING) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            ensureChannel(manager)
            manager.notify(NOTICE_ID, buildNotice(configName))
        }
    }

    private fun startForegroundWithNotice(configName: String, restoring: Boolean = false) {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager != null) ensureChannel(manager)
        val notification = buildNotice(configName, restoring)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTICE_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTICE_ID, notification)
        }
    }

    private fun setupLibboxOnce() {
        synchronized(SingBoxVpnService::class.java) {
            if (libboxSetupDone) return
            val base = File(filesDir, "sing-box").apply { mkdirs() }
            go.Seq.setContext(applicationContext)
            Libbox.setup(SetupOptions().apply {
                basePath = base.absolutePath
                workingPath = base.absolutePath
                tempPath = cacheDir.absolutePath
                fixAndroidStack = true
                logMaxLines = 100L
            })
            libboxSetupDone = true
        }
    }

    companion object {
        const val ACTION_STOP = "anyfree.tools.wlan.STOP_SINGBOX"
        const val ACTION_START = "anyfree.tools.wlan.START_SINGBOX"
        private const val ACTION_RETEST = "anyfree.tools.wlan.RETEST_SINGBOX"
        const val EXTRA_CONFIG_NAME = "config_name"
        const val EXTRA_GENERATION = "generation"
        internal const val CHANNEL_ID = "anyfree_singbox"
        private const val NOTICE_ID = 3

        @Volatile
        private var libboxSetupDone = false

        fun start(
            context: Context,
            configName: String,
            gen: Long = SingBoxEngine.currentGeneration()
        ) {
            val intent = Intent(context, SingBoxVpnService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_CONFIG_NAME, configName)
                .putExtra(EXTRA_GENERATION, gen)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun retest(context: Context): Boolean {
            if (SingBoxEngine.status.value != EngineStatus.RUNNING) return false
            return runCatching {
                context.startService(Intent(context, SingBoxVpnService::class.java).setAction(ACTION_RETEST)
                    .putExtra(EXTRA_GENERATION, SingBoxEngine.currentGeneration())) != null
            }.getOrDefault(false)
        }

        fun stop(context: Context, generation: Long) {
            runCatching {
                context.startService(
                    Intent(context, SingBoxVpnService::class.java).setAction(ACTION_STOP)
                        .putExtra(EXTRA_GENERATION, generation)
                )
            }
        }

        fun retireFailed(context: Context) {
            runCatching { context.stopService(Intent(context, SingBoxVpnService::class.java)) }
        }
    }
}

// gomobile 迭代器小工具
internal fun stringIterator(values: List<String>): StringIterator {
    val iterator = values.iterator()
    return object : StringIterator {
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun len(): Int = values.size
        override fun next(): String = iterator.next()
    }
}

private fun StringIterator.forEachString(action: (String) -> Unit) {
    while (hasNext()) action(next())
}

private fun RoutePrefixIterator.forEachPrefix(action: (RoutePrefix) -> Unit) {
    while (hasNext()) action(next())
}

private fun RoutePrefixIterator.toPrefixList(): List<RoutePrefix> {
    val list = mutableListOf<RoutePrefix>()
    while (hasNext()) list += next()
    return list
}

private fun RoutePrefix.toIpPrefix(): IpPrefix =
    IpPrefix(InetAddress.getByName(address()), prefix())
