package anyfree.tools.wlan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.widget.Toast
import anyfree.tools.core.LanDomains
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 本地通道：只接管 DNS 查询，广告拦截、直连分流、抓包共用这一条。
 *
 * 做法：把系统 DNS 指向通道内的 10.8.0.1 和 fdfe:dcba:9876::1，
 * 只路由这两个地址，其他流量不进通道，速度不受影响。
 * IPv6 的也要宣告：双栈网络下系统可能拿 IPv6 DNS 地址查询，
 * 只宣告 IPv4 这类查询不进通道，拦截和抓包都会漏。广告拦截开着时
 * 还路由写死解析入口的服务 IP（HardcodedDns）：应用绕过系统 DNS
 * 直接问公共 DNS/DoH/HTTPDNS 也进通道，UDP/TCP 53 照常过规则应答
 * （TcpDns，系统截断回退走 TCP 也不黑洞），
 * 其余端口快速拒绝逼它降级回系统 DNS。查询逐条过规则：
 * 命中广告名单回 NXDOMAIN；直连名单走直连 DNS；其余走上游 DNS。
 *
 * WireGuard/OpenVPN 真内核走 sing-box 全开通道，互斥（安卓只能开一个 VPN）。
 */
/**
 * TUN 读到 -1 是通道被系统收走（EOF），读到 0 同样不是包。
 * 原先 length<=0 一律 continue：EOF 后 read 立刻再返回 -1，
 * 读线程满速空转烧电，状态还挂着「运行中」假在线，
 * 循环尾的断通道收尾永远走不到。纯函数。
 */
internal fun tunnelReadEnded(length: Int): Boolean = length <= 0

internal inline fun readTunnelPackets(
    input: InputStream,
    current: () -> Boolean,
    handle: (ByteArray) -> Unit
) {
    val buffer = ByteArray(32767)
    while (current()) {
        val length = try {
            input.read(buffer)
        } catch (_: IOException) {
            return
        }
        if (tunnelReadEnded(length) || !current()) return
        handle(buffer.copyOf(length))
    }
}

/** 排队查询最长等多久还值得处理：系统解析器约 5 秒就重试。 */
internal const val QUEUED_QUERY_MAX_AGE_MS = 4_000L

/**
 * 出队时这条查询还值不值得处理。原先入队不带时刻/代次：
 * 上游全灭时 24 个线程各堵约 3.2 秒、合并副本最长等 15 秒，
 * 512 队列排满后队尾查询排队一分钟量级，出队还照常向上游
 * 发问——系统早已超时重试，陈旧查询反而堵住新查询、记抓包
 * 统计；拦截开关原地重建后旧队列还继续发问，应答写向已关的
 * 旧 fd。换了通道代次或排队超过 [QUEUED_QUERY_MAX_AGE_MS]
 * 直接丢：丢弃是瞬间的事，队尾陈旧查询一串丢完，新查询
 * 立刻轮到；系统重试的那条也在新位置排着。纯函数。
 */
internal fun shouldHandleQueuedQuery(
    enqueuedGeneration: Long,
    currentGeneration: Long,
    enqueuedAtNanos: Long,
    nowNanos: Long
): Boolean =
    enqueuedGeneration == currentGeneration &&
        nowNanos - enqueuedAtNanos <= QUEUED_QUERY_MAX_AGE_MS * 1_000_000L

class LocalVpnService : VpnService() {
    private val handoff = VpnHandoff(this)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tunnel: ParcelFileDescriptor? = null
    private val running get() = tunnel != null
    private var tunnelStartId = 0
    private var ownedCommand = 0L
    private val backoff = TunnelBackoff()
    private val repair = ElapsedTask(mainHandler)
    private val wake = WakeRecovery(this) { asleep ->
        repair.resume()
        if (running && commands.isCurrent(ownedCommand)) {
            AutoOptimize.resumeRetryClock(asleep >= LONG_SLEEP_MS || fallback && !NetworkWatch.validated)
        }
    }
    @Volatile private var fallback = false
    private val routedAds get() = TunnelState.filter.value.enabled
    // 冷启动时几十条查询一起到，每条都堵在等上游上：4 个线程会排队排到
    // 系统先超时。24 个并发够用；队列满了直接丢，系统会重试，
    // 比排队处理已经过期的查询强。
    private val workers = ThreadPoolExecutor(
        24, 24, 60, TimeUnit.SECONDS,
        ArrayBlockingQueue(512),
        ThreadPoolExecutor.DiscardPolicy()
    ).apply {
        // 核心线程闲置也回收：冷启动冲起 24 条后通道挂 24 小时，
        // 不回收就一直占着内存；下条查询来再起，代价可忽略
        allowCoreThreadTimeOut(true)
    }
    // 通道代次：停通道/真断就递增，排队中的旧查询出队时认代次
    // 直接丢（见 shouldHandleQueuedQuery），不向上游白发问
    private val tunnelGeneration = AtomicLong(0)
    // TCP DNS 查询走独立有界池：不和 UDP 抢线程（TCP 洪水堵不住
    // 普通解析），也不一查询一线程（64 会话×32 待答理论 2048 条）。
    // 32 线程+256 排队，池满当场回 SERVFAIL 让解析器重试，不挂等。
    private val tcpWorkers = BoundedTaskPool(32, 256, "anyfree-tcp-dns")
    // TCP DNS 会话：读线程喂段、工作线程回答案，共用一把锁串行化
    private val tcpLock = Any()
    private val tcpSessions = HashMap<String, TcpDnsSession>()
    private val tcpIsnRandom = java.security.SecureRandom()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        tunnelStartId = startId
        val command = intent?.getLongExtra(EXTRA_COMMAND, 0L) ?: 0L
        if (command != 0L && !commands.isCurrent(command)) {
            if (running || repair.pending || anyEngineActive(TunnelState.status.value)) return START_STICKY
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_START || intent?.action == ACTION_STOP) handoff.cancel()
        if (intent?.action == ACTION_STOP) {
            val userStop = command == 0L && (running || repair.pending)
            if (userStop) commands.invalidate()
            // 用户主动关：清掉恢复记录，开机不再自己开起来
            EnginePrefs.clearLastEngineIf(this, LastEngine.LOCAL)
            stopTunnel()
            if (userStop) AutoOptimize.stopAll(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (repair.pending && intent?.action != ACTION_START) return START_STICKY
        if (intent?.action == ACTION_RESTART) {
            // 广告拦截开关变了：路由集跟着变（开才路由写死解析入口），
            // 原地重建通道，不清恢复记录。没在跑就不顺手把它开起来。
            // 全开/WireGuard 已在开（备份恢复刚切过去、界面紧接着又调
            // 重启本地）就别重建：安卓只能一个 VPN，重建会把刚切的顶掉。
            if (running && SingBoxEngine.status.value == EngineStatus.STARTING) {
                TunnelState.filter.value = FilterRoute(routedAds)
                return START_STICKY
            }
            if (anyEngineActive(SingBoxEngine.status.value) ||
                anyEngineActive(WireGuardEngine.status.value)
            ) {
                stopTunnel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (!running) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (!intent.getBooleanExtra(EXTRA_FORCE, false) && routedAds == EnginePrefs.adBlockEnabled(this)) {
                TunnelState.filter.value = FilterRoute(routedAds)
                return START_STICKY
            }
        }
        if (intent?.action != ACTION_START && intent?.action != ACTION_RESTART && !running) {
            handoff.systemStart(LastEngine.LOCAL, intent == null, startId) {
                startForegroundWithNotice(restoring = true)
            }?.let { return it }
        }
        ownedCommand = commands.current()
        val wasFallback = fallback
        val restoredFallback = EnginePrefs.inFallback(this)
        fallback = intent?.getBooleanExtra(EXTRA_FALLBACK, restoredFallback) ?: restoredFallback
        fallback = fallback && !EnginePrefs.vpnDisabled(this)
        repair.cancel()
        wake.start()
        NetworkWatch.ensureStarted(this)
        if (running && intent?.action != ACTION_RESTART) {
            if (wasFallback != fallback || restoredFallback != fallback) {
                EnginePrefs.setLastEngine(this, LastEngine.LOCAL, fallback)
                runCatching { startForegroundWithNotice() }
            }
            if (routedAds != EnginePrefs.adBlockEnabled(this)) establishTunnel(startId, rebuilding = true)
            if (running && fallback) AutoOptimize.onFallbackActive(this)
            return START_STICKY
        }
        val result = establishTunnel(startId, rebuilding = intent?.action == ACTION_RESTART)
        if (running && fallback && intent?.action != ACTION_RESTART) {
            if (restoredFallback) AutoOptimize.onLinkReady(this) else AutoOptimize.onFallbackActive(this)
        }
        return result
    }

    private fun establishTunnel(startId: Int, rebuilding: Boolean): Int {
        if (!running && runCatching { startForegroundWithNotice() }.isFailure) {
            TunnelState.setStatus(EngineStatus.FAILED, "无法在后台运行")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // 系统常开/粘性重启不经 start()：这里同样预热（门防重复）
        prewarmRules(this)
        if (!running) TunnelState.setStatus(EngineStatus.STARTING)
        val routeAds = EnginePrefs.adBlockEnabled(this)
        val established = try {
            Builder()
                .setBlocking(true)
                .setSession("AnyFREE：WLAN")
                .setMtu(1500)
                .addAddress("10.8.0.2", 32)
                .addAddress("fdfe:dcba:9876::2", 128)
                .addDnsServer("10.8.0.1")
                .addDnsServer("fdfe:dcba:9876::1")
                .addRoute("10.8.0.1", 32)
                .addRoute("fdfe:dcba:9876::1", 128)
                .apply {
                    // 计流量跟底层网络走（与全开/WireGuard 同口径）：不设的话
                    // targetSdk 29+ 的 VPN 默认算计流量，在家连 WiFi 应用也
                    // 以为在用流量，「仅 WiFi 下载/同步」全被推迟；设 false
                    // 是继承底层——WiFi 不计、户外流量照计，应用自己省流量。
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setMetered(false)
                    }
                    // 系统 VPN 设置里点这个连接能打开 app，不点个寂寞
                    setConfigureIntent(
                        PendingIntent.getActivity(
                            this@LocalVpnService, 0,
                            Intent(this@LocalVpnService, MainActivity::class.java),
                            PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                    // 自己的流量不进通道，防回环（上游查询也靠 protect 双保险）
                    runCatching { addDisallowedApplication(packageName) }
                    if (routeAds) {
                        // 写死解析入口的服务 IP 也进通道：UDP 53 过规则
                        // 应答，其余端口快速拒绝。单个路由加不上不拖垮整条。
                        for (address in HardcodedDns.routeAddresses()) {
                            runCatching {
                                addRoute(address, if (':' in address) 128 else 32)
                            }
                        }
                    }
                }
                .establish()
        } catch (_: Exception) { null }
        if (established == null) {
            if (running && vpnAuthorized(this)) {
                TunnelState.filter.value = FilterRoute(routedAds)
                Toast.makeText(this, "通道未更新，仍在使用原线路", Toast.LENGTH_SHORT).show()
                return START_STICKY
            }
            if (!running && scheduleRepair()) return START_STICKY
            AutoOptimize.onLocalStopped()
            releaseTunnel()
            AlwaysOnState.clearIf(this)
            val authorized = vpnAuthorized(this)
            if (!authorized) EnginePrefs.clearLastEngineIf(this, LastEngine.LOCAL)
            val message = if (authorized) "直连通道未能开启" else "未授权，通道未开"
            TunnelState.setStatus(EngineStatus.FAILED, message)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (running) releaseTunnel()
        TunnelState.filter.value = FilterRoute(routeAds)
        tunnel = established
        TunnelState.setStatus(EngineStatus.RUNNING)
        if (rebuilding) runCatching { startForegroundWithNotice() }
        val generation = tunnelGeneration.get()
        val input = FileInputStream(established.fileDescriptor)
        val output = FileOutputStream(established.fileDescriptor)
        Thread({ readLoop(input, output, generation) }, "anyfree-tunnel").apply {
            isDaemon = true
            start()
        }
        AlwaysOnState.update(this, LastEngine.LOCAL)
        // 只读缓存判定：onStartCommand 在主线程，冷缓存不能当场
        // 播种+解析几十份配置；UNKNOWN 交给 start 后台决定
        val vpnDecision = AutoOptimize.currentVpnUseDecision(this)
        if (!rebuilding && !fallback &&
            AlwaysOnState.isLockdown(LastEngine.LOCAL) &&
            vpnDecision != VpnUseDecision.NO_VPN &&
            // 全开刚失败退回直连的就别再弹回去，来回切是死循环
            SingBoxEngine.status.value != EngineStatus.FAILED
        ) {
            // 锁定开着，本地通道只路由 DNS，其余流量会被系统挡死；
            // 能全开就切全开（它会来关本地通道），不留假在线。
            // 读线程已先起：全开配置生成当场失败时本地还能应答 DNS。
            if (vpnDecision == VpnUseDecision.UNKNOWN) {
                // 后台决定可能退回直连：先记本地恢复记录，
                // 真切全开后全开自己会改记，不留恢复空档
                EnginePrefs.setLastEngine(this, LastEngine.LOCAL)
            }
            AutoOptimize.start(this)
            return START_STICKY
        }
        fallback = fallback && !EnginePrefs.vpnDisabled(this)
        if (commands.isCurrent(ownedCommand)) EnginePrefs.setLastEngine(this, LastEngine.LOCAL, fallback)
        if (restartCommand == ownedCommand) {
            restartCommand = null
            AutoOptimize.history.record(RecoveryKind.DIRECT_BACK)
        }
        return START_STICKY
    }

    private fun canRepair() = commands.isCurrent(ownedCommand) && ownsLocalRecovery(EnginePrefs.lastEngine(this), vpnAuthorized(this),
        AutoOptimize.deciding.value, SingBoxEngine.status.value, WireGuardEngine.status.value)

    private fun scheduleRepair(): Boolean {
        if (!canRepair()) return false
        val delay = backoff.nextDelay(android.os.SystemClock.elapsedRealtime()) ?: run {
            AutoOptimize.history.record(RecoveryKind.DIRECT_FAILED)
            return false
        }
        val generation = tunnelGeneration.get()
        TunnelState.setStatus(EngineStatus.STARTING)
        repair.schedule(delay) {
            if (generation != tunnelGeneration.get()) return@schedule
            if (canRepair()) {
                fallback = EnginePrefs.inFallback(this) && !EnginePrefs.vpnDisabled(this)
                establishTunnel(tunnelStartId, rebuilding = true)
                if (running) {
                    AutoOptimize.history.record(RecoveryKind.DIRECT_BACK)
                    if (fallback) AutoOptimize.onFallbackActive(this)
                }
            } else {
                if (!vpnAuthorized(this)) EnginePrefs.clearLastEngineIf(this, LastEngine.LOCAL)
                stopTunnel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(tunnelStartId)
            }
        } ?: return false
        runCatching { startForegroundWithNotice(restoring = true) }
        AutoOptimize.history.record(RecoveryKind.DIRECT_REPAIR)
        return true
    }

    override fun onRevoke() {
        val generation = tunnelGeneration.get()
        mainHandler.post {
            if (generation != tunnelGeneration.get() || !commands.isCurrent(ownedCommand)) return@post
            handoff.cancel()
            EnginePrefs.clearLastEngineIf(this, LastEngine.LOCAL)
            stopTunnel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(tunnelStartId)
        }
    }

    override fun onDestroy() {
        wake.stop()
        handoff.cancel()
        val interrupted = (running || repair.pending) && canRepair()
        if (running || repair.pending) stopTunnel() else tunnelGeneration.incrementAndGet()
        workers.shutdownNow()
        tcpWorkers.shutdownNow()
        if (interrupted) restoreLostService(applicationContext, ownedCommand)
        super.onDestroy()
    }

    private fun releaseTunnel() {
        // 先作废代次再清队列：读线程竞态下刚入队的旧查询
        // 出队时也认得出是上一代，直接丢不发问
        tunnelGeneration.incrementAndGet()
        runCatching { tunnel?.close() }
        tunnel = null
        workers.queue.clear()
        tcpWorkers.clearQueued()
        synchronized(tcpLock) { tcpSessions.clear() }
    }

    private fun stopTunnel(failed: Boolean = false) {
        if (commands.isCurrent(ownedCommand)) AutoOptimize.onLocalStopped()
        repair.cancel()
        releaseTunnel()
        AlwaysOnState.clearIf(this)
        if (failed) {
            TunnelState.setStatus(EngineStatus.FAILED, "通道已断，重新开启")
        } else if (TunnelState.status.value == EngineStatus.RUNNING ||
            TunnelState.status.value == EngineStatus.STARTING
        ) {
            TunnelState.setStatus(EngineStatus.STOPPED)
        }
    }

    private fun readLoop(input: FileInputStream, output: FileOutputStream, generation: Long) {
        val writeLock = Any()
        readTunnelPackets(input, { generation == tunnelGeneration.get() }) { packet ->
            val length = packet.size
            val query = DnsPacket.parseQuery(packet, length)
            if (query == null) {
                // TCP 53（通道地址或写死解析入口）：接进来走同一条
                // 拦截管线；其余写死 DoH/DoT/HTTPDNS 的连接回
                // RST/ICMP 不可达让它立刻失败降级回系统 DNS，
                // 丢进黑洞只会等超时
                if (handleTcpDns(packet, length, output, writeLock, generation)) return@readTunnelPackets
                val reject = HardcodedDns.rejectResponse(packet, length) ?: return@readTunnelPackets
                synchronized(writeLock) {
                    runCatching { output.write(reject) }
                }
                return@readTunnelPackets
            }
            val enqueuedAt = System.nanoTime()
            workers.execute {
                if (!shouldHandleQueuedQuery(
                        generation, tunnelGeneration.get(),
                        enqueuedAt, System.nanoTime()
                    )
                ) return@execute
                val response = handleQuery(query) ?: return@execute
                if (generation != tunnelGeneration.get()) return@execute
                val wrapped = DnsPacket.wrapResponse(query, response)
                synchronized(writeLock) {
                    runCatching { output.write(wrapped) }
                }
            }
        }
        mainHandler.post {
            if (!running || generation != tunnelGeneration.get()) return@post
            releaseTunnel()
            AlwaysOnState.clearIf(this)
            if (scheduleRepair()) return@post
            if (!vpnAuthorized(this)) EnginePrefs.clearLastEngineIf(this, LastEngine.LOCAL)
            stopTunnel(failed = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(tunnelStartId)
        }
    }

    /**
     * TCP 53 段处理：是发往通道 DNS 地址、或广告拦截开着时发往
     * 写死解析入口的 53 端口，就接进会话状态机；凑齐的查询逐条
     * 走与 UDP 相同的管线。不是这类段返回 false，交给快速拒绝。
     * 没握手就来的数据段也返回 false，由拒绝逻辑回 RST。
     */
    private fun handleTcpDns(
        packet: ByteArray,
        length: Int,
        output: FileOutputStream,
        writeLock: Any,
        generation: Long
    ): Boolean {
        val seg = TcpDns.parse(packet, length) ?: return false
        if (seg.dstPort != 53) return false
        // 地址直接按字节比对：IPv6 文本写法各系统不一，字符串比对会漏；
        // 也不再先把目的地址格式化成十六进制串再查集合，读线程每段都付
        val isChannelDns = channelDnsAddresses.any { it.contentEquals(seg.dstIp) }
        if (!isChannelDns &&
            !(EnginePrefs.adBlockEnabled(this) &&
                hardcodedDnsAddresses.any { it.contentEquals(seg.dstIp) })
        ) {
            return false
        }
        // 会话键只算一次：原先查表/登记/移除各算一遍
        val segKey = seg.key
        val now = System.currentTimeMillis()
        val result: TcpDnsSession.Result
        val session: TcpDnsSession
        synchronized(tcpLock) {
            if (generation != tunnelGeneration.get()) return true
            // 久置会话清掉，会话数封顶防连接洪水吃内存
            tcpSessions.values.removeAll { now - it.lastActiveMs > 120_000 || it.closed }
            val existing = tcpSessions[segKey]
            session = existing ?: run {
                if (!seg.syn || seg.ackFlag) return false
                if (tcpSessions.size >= 64) return false
                TcpDnsSession(
                    seg, tcpIsnRandom.nextInt().toLong(), now
                ) { tcpIsnRandom.nextInt().toLong() }
                    .also { tcpSessions[segKey] = it }
            }
            result = session.onSegment(seg, now)
            if (session.closed) tcpSessions.remove(segKey)
            writePackets(output, writeLock, result.packets)
        }
        for (payload in result.queries) {
            submitTcpQuery(
                session, seg, payload, output, writeLock, generation,
                result.generation
            )
        }
        return true
    }

    /**
     * 一条 TCP 查询走拦截管线，进独立有界池（见 tcpWorkers）。
     * 池满不静默丢弃：当场回 SERVFAIL，解析器立刻重试，
     * TCP 对方不会挂到超时。拒绝后待答腾位放出的排队查询
     * 用循环接着处理，不递归——接收缓冲里能排几千条小查询，
     * 逐条递归回 SERVFAIL 会把调用栈撑爆。
     */
    private fun submitTcpQuery(
        session: TcpDnsSession,
        seg: TcpDns.Segment,
        payload: ByteArray,
        output: FileOutputStream,
        writeLock: Any,
        generation: Long,
        connectionGeneration: Long
    ) {
        val queue = ArrayDeque<ByteArray>()
        queue.addLast(payload)
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            val enqueuedAt = System.nanoTime()
            val accepted = tcpWorkers.submit {
                // 问它的连接已被同四元组新连接顶替：不查上游、
                // 不记抓包，答案更不许灌进新连接
                if (connectionGeneration != session.connectionGeneration) {
                    return@submit
                }
                if (!shouldHandleQueuedQuery(
                        generation, tunnelGeneration.get(),
                        enqueuedAt, System.nanoTime()
                    )
                ) {
                    // 同一代只是排队太久：TCP 对方还在等，回 SERVFAIL
                    // 让它重试并腾出待答位；换了代会话已死，静默丢
                    if (generation == tunnelGeneration.get()) {
                        val expired = deliverTcpResponse(
                            session, output, writeLock,
                            DnsPacket.headerOnlyResponse(next, rcode = 2),
                            connectionGeneration
                        )
                        for (queued in expired.queries) {
                            submitTcpQuery(
                                session, seg, queued, output, writeLock,
                                generation, expired.generation
                            )
                        }
                    }
                    return@submit
                }
                val question = DnsPacket.parseQuestion(next)
                val response = if (question == null) {
                    DnsPacket.headerOnlyResponse(next, rcode = 1) // FORMERR
                } else {
                    val query = DnsPacket.Query(
                        seg.srcIp, seg.dstIp, seg.srcPort, seg.dstPort,
                        next, question.first, question.second, seg.ipVersion
                    )
                    // 上游全失败也回 SERVFAIL：TCP 对方在等答案，
                    // 不回就挂到它超时，UDP 那套"不回等重试"不适用
                    handleQuery(query) ?: DnsPacket.headerOnlyResponse(next, rcode = 2)
                }
                val result = deliverTcpResponse(
                    session, output, writeLock, response, connectionGeneration
                )
                // 待答腾位后排队的查询接着处理
                for (queued in result.queries) {
                    submitTcpQuery(
                        session, seg, queued, output, writeLock,
                        generation, result.generation
                    )
                }
            }
            if (!accepted) {
                val result = deliverTcpResponse(
                    session, output, writeLock,
                    DnsPacket.headerOnlyResponse(next, rcode = 2), // SERVFAIL
                    connectionGeneration
                )
                queue.addAll(result.queries)
            }
        }
    }

    /** 答案交回状态机并把要发的包写进 TUN，返回状态机结果。 */
    private fun deliverTcpResponse(
        session: TcpDnsSession,
        output: FileOutputStream,
        writeLock: Any,
        response: ByteArray,
        connectionGeneration: Long
    ): TcpDnsSession.Result = synchronized(tcpLock) {
        val result = session.onResponse(
            response, System.currentTimeMillis(), connectionGeneration
        )
        // 只摘自己：同键可能已经是新会话，旧会话的迟到答案
        // 不许把新会话从表里摘掉害它吃 RST
        if (session.closed && tcpSessions[session.key] === session) {
            tcpSessions.remove(session.key)
        }
        writePackets(output, writeLock, result.packets)
        result
    }

    private fun writePackets(
        output: FileOutputStream,
        writeLock: Any,
        packets: List<ByteArray>
    ) {
        if (packets.isEmpty()) return
        synchronized(writeLock) {
            for (packet in packets) runCatching { output.write(packet) }
        }
    }

    /**
     * 记一条抓包：开着才造记录（应答 IP 解析也在记录构造里，
     * 关着一并省掉），关着只计数。计数口径与开着时一模一样，
     * 抓包页的已抓/拦截数字不因关抓包停摆。
     */
    private inline fun recordCapture(
        capture: Boolean,
        blocked: Boolean = false,
        entry: () -> CaptureEntry
    ) {
        if (capture && EnginePrefs.captureEnabled(this)) {
            val record = entry()
            TunnelState.addEntry(if (fallback && !blocked && record.route == "直连")
                record.copy(action = "临时直连") else record)
        } else {
            TunnelState.recordCounts(1, if (blocked) 1 else 0)
        }
    }

    private fun dnsEntry(query: DnsPacket.Query, upstream: String, response: ByteArray?, started: Long,
        lan: Boolean = false): CaptureEntry {
        val answers = response?.let(DnsPacket::parseAnswers).orEmpty()
        return CaptureEntry(
            System.currentTimeMillis(), query.host, query.qtypeLabel, "直连", upstream,
            latencyMs = elapsedMs(started), answers = answers,
            reason = when {
                upstream == "缓存" -> "命中 DNS 缓存，未向上游查询"
                lan -> "局域网设备名"
                fallback -> ""
                else -> "仅用直连模式"
            },
            dnsResult = dnsCaptureResult(response, answers.isNotEmpty())
        )
    }

    /** 返回要回给系统的 DNS 应答字节，null 表示不回（系统会重试）。 */
    private fun handleQuery(query: DnsPacket.Query): ByteArray? {
        val capture = EnginePrefs.captureEnabled(this)
        val adBlock = EnginePrefs.adBlockEnabled(this)
        val direct = DirectRules.isDirect(query.host)
        val started = System.nanoTime()

        if (AdBlock.isBlocked(this, query.host, builtinEnabled = adBlock)) {
            BlockStats.record(this)
            recordCapture(capture, blocked = true) {
                CaptureEntry(
                    System.currentTimeMillis(), query.host,
                    query.qtypeLabel, "已拦截", "本地规则",
                    dnsResult = CaptureResult.BLOCKED,
                    reason = if (UserRules.cachedMatch(query.host)?.action == UserRuleAction.BLOCK)
                        "命中你的拦截规则" else "命中广告规则"
                )
            }
            return DnsPacket.nxDomainResponse(query.dnsPayload)
        }

        // 内网名（nas.lan、router.local、单标签、私网反向）只有
        // 当前网络自己的 DNS 答得出来：只问路由器，问不到就本地
        // 失败，绝不送 223.5.5.5/借来的 DNS 泄漏内网设备名。
        // 排在广告/用户拦截后面：用户点了拦截的内网名照拦。
        if (LanDomains.isLanHost(query.host)) {
            return handleLanQuery(query, capture, started, adBlock)
        }

        // 直连域名的 HTTPS/SVCB 带 IP 提示，浏览器按提示直连就绕过
        // Watt 优选。本地回 NODATA 逼它退回 A 记录，优选才算数。
        if (DirectRules.suppressSvcb(direct, query.qtype)) {
            recordCapture(capture) {
                CaptureEntry(
                    System.currentTimeMillis(), query.host,
                    query.qtypeLabel, "直连", "本地规则",
                    latencyMs = elapsedMs(started), reason = "优选直连地址",
                    dnsResult = CaptureResult.PREFER_ADDRESS
                )
            }
            return DnsPacket.noDataResponse(query.dnsPayload)
        }

        // 直连域名 AAAA：有新鲜优选 IP 时回 NODATA，逼系统用优选的
        // IPv4（双栈下 IPv6 优先，优选会白测）；没优选照常放行，
        // 只顺手触发后台测速，下次就有优选可走。
        if (direct && query.qtype == 28) {
            if (DirectRules.suppressAaaa(direct, query.qtype, WattRoute.cachedIp(query.host) != null)) {
                recordCapture(capture) {
                    CaptureEntry(
                        System.currentTimeMillis(), query.host,
                        query.qtypeLabel, "直连", "本地规则",
                        latencyMs = elapsedMs(started), reason = "已有优选地址",
                        dnsResult = CaptureResult.PREFER_IPV4
                    )
                }
                return DnsPacket.noDataResponse(query.dnsPayload)
            }
            WattRoute.refreshAsync(query.host)
        }

        // Watt 选路：直连域名 A 查询命中优选 IP 缓存就直接应答；
        // 没命中先照常转发，同时后台测速，下次查询就走最快的 IP。
        if (direct && query.qtype == 1) {
            val bestIp = WattRoute.cachedIp(query.host)
            if (bestIp != null) {
                val synthesized = DnsPacket.aRecordResponse(query.dnsPayload, bestIp)
                if (synthesized != null) {
                    recordCapture(capture) {
                        CaptureEntry(
                            System.currentTimeMillis(), query.host, query.qtypeLabel,
                            "直连", "优选 IP", reason = "使用优选地址",
                            dnsResult = CaptureResult.RESOLVED,
                            latencyMs = elapsedMs(started),
                            answers = listOf(bestIp)
                        )
                    }
                    return synthesized
                }
            } else {
                WattRoute.refreshAsync(query.host)
            }
        }

        val network = DnsNetwork.current
        val (upstream, upstreamChain) = resolveUpstreamChoice(direct)

        // 应答缓存：拦截/用户规则已在上面判过，缓存不会绕过规则；
        // 命中不再等上游往返。切网时 NetworkWatch 清空。
        val now = System.currentTimeMillis()
        val cached = network.cache.get(
            query.dnsPayload, query.host, query.qtype, upstream, now
        )
        if (cached != null) {
            // 旧缓存里可能躺着 cloaking 应答（规则更新/用户新定拦截后），
            // 命中缓存也要过链检查，不能绕过
            cloakBlock(query, cached, adBlock, capture)?.let { return it }
            recordCapture(capture) { dnsEntry(query, "缓存", cached, started) }
            return cached
        }

        val forwarded = coalescedForward(query, upstreamChain, network)
        val response = forwarded?.first
        // 改道 cloaking：查询名干净、CNAME/SVCB 链上指向广告/追踪域，整条按拦截，
        // 且不进缓存（进了每次命中还要再拦，不如根本不存）
        if (response != null) {
            cloakBlock(query, response, adBlock, capture)?.let { return it }
            network.cache.put(
                query.dnsPayload, query.host, query.qtype, upstream, response,
                System.currentTimeMillis()
            )
        }
        recordCapture(capture) { dnsEntry(query, forwarded?.second ?: upstream, response, started) }
        return response
    }

    /**
     * 应答改道链（CNAME/SVCB）指向被拦域名时返回 NXDOMAIN 并记拦截，否则 null。
     * 抓包上游写明链上命中的名字，用户看得出为什么被拦，
     * 也能对查询名点放行解除（明确放行后不再查链）。
     */
    private fun cloakBlock(
        query: DnsPacket.Query,
        response: ByteArray,
        adBlock: Boolean,
        capture: Boolean
    ): ByteArray? {
        val target = AdBlock.cloakedTarget(
            this, query.host, DnsPacket.parseCnameChain(response), adBlock
        ) ?: return null
        BlockStats.record(this)
        recordCapture(capture, blocked = true) {
            CaptureEntry(
                System.currentTimeMillis(), query.host,
                query.qtypeLabel, "已拦截", "→ $target", reason = "应答中的目标命中拦截规则",
                dnsResult = CaptureResult.BLOCKED, responseRoute = if (fallback) "临时直连" else "直连"
            )
        }
        return DnsPacket.nxDomainResponse(query.dnsPayload)
    }

    /**
     * 内网名只问当前网络的 DNS（现读，切网立刻换新路由器）。
     * 一张网都没有可用 DNS 就回 NXDOMAIN 本地失败：送公共 DNS
     * 既答不出来又泄漏内网设备名。应答照常进缓存，缓存键带
     * 路由器地址，切网时 NetworkWatch 本来就会清空。
     */
    private fun handleLanQuery(
        query: DnsPacket.Query,
        capture: Boolean,
        started: Long,
        adBlock: Boolean
    ): ByteArray? {
        val network = DnsNetwork.current
        val servers = LanDns.currentServers(this)
        if (servers.isEmpty()) {
            recordCapture(capture) {
                CaptureEntry(
                    System.currentTimeMillis(), query.host,
                    query.qtypeLabel, "未发出", "本地规则",
                    latencyMs = elapsedMs(started), reason = "内网名称不发往公网",
                    dnsResult = CaptureResult.NO_LAN_DNS
                )
            }
            return DnsPacket.nxDomainResponse(query.dnsPayload)
        }
        val cacheKey = servers.joinToString(",")
        val now = System.currentTimeMillis()
        val cached = network.cache.get(
            query.dnsPayload, query.host, query.qtype, cacheKey, now
        )
        if (cached != null) {
            cloakBlock(query, cached, adBlock, capture)?.let { return it }
            recordCapture(capture) { dnsEntry(query, "缓存", cached, started, lan = true) }
            return cached
        }
        // 只在路由器之间互备，不带国内公共 DNS 备用（那是泄漏）
        val forwarded = coalescedForward(query, servers, network, lan = true)
        val response = forwarded?.first
        if (response != null) {
            cloakBlock(query, response, adBlock, capture)?.let { return it }
            network.cache.put(
                query.dnsPayload, query.host, query.qtype, cacheKey, response,
                System.currentTimeMillis()
            )
        }
        recordCapture(capture) {
            dnsEntry(query, forwarded?.second ?: servers.first(), response, started, lan = true)
        }
        return response
    }

    private fun elapsedMs(startedNanos: Long): Int =
        ((System.nanoTime() - startedNanos) / 1_000_000).toInt().coerceAtLeast(0)

    // 非直连上游选择按配置代次/开关缓存：原先每条查询都重扫
    // 配置列表挑默认节点、切分 DNS 字符串、逐个判借用资格
    private val upstreamChoiceCache = UpstreamChoiceCache()
    private val directUpstreamChoice: Pair<String, List<String>> =
        "223.5.5.5" to DnsUpstream.chain("223.5.5.5")

    /** 主上游 + 备用链。直连域名固定走国内 DNS；其余借默认配置的。 */
    private fun resolveUpstreamChoice(
        direct: Boolean
    ): Pair<String, List<String>> {
        if (direct) return directUpstreamChoice
        val vpnDisabled = EnginePrefs.vpnDisabled(this)
        val upstreamDns = EnginePrefs.upstreamDns(this)
        return upstreamChoiceCache.get(
            VpnConfigStore.generation(), vpnDisabled, upstreamDns
        ) {
            if (!vpnDisabled) {
                // 本地通道单独跑时，借默认配置的 DNS（WireGuard 优先）；
                // 没有就用默认上游
                val config = VpnConfigStore.defaultConfig(this)
                val dns = config?.dns?.split(",", " ")
                    ?.firstOrNull { DnsUpstream.usableBorrowed(it) }
                // 配置里多是隧道内私网 DNS（10.2.0.1 一类），直连问过去
                // 每条都等到超时；借不到公网的就用默认上游，别借了个死的
                if (!dns.isNullOrBlank()) return@get dns.trim()
            }
            upstreamDns
        }
    }

    /**
     * 同键查询合并后向上游问（见 DnsCoalesce）：领队真问，
     * 副本等领队答案换上自己的事务 ID/问题段。领队卡死
     * （等满 15 秒，覆盖整条上游链最坏耗时）副本自己问；
     * 领队明确失败共享失败，不在上游故障时放大流量。
     * 形态不普通或在途表满就不合并，照常单独问。
     */
    private fun coalescedForward(
        query: DnsPacket.Query,
        chain: List<String>,
        network: DnsNetwork,
        lan: Boolean = false
    ): Pair<ByteArray, String>? {
        fun forward() = network.upstream.resolve(chain, lan,
            udp = { server, sends, wait -> askUdp(query.dnsPayload, server, sends, wait) },
            tcp = { server -> forwardTcp(query.dnsPayload, server) })
        val key = dnsInFlightKey(query.dnsPayload, query.host, query.qtype, chain)
            ?: return forward()
        val ticket = network.inFlight.acquire(key) ?: return forward()
        if (ticket.isLeader) {
            val result = try {
                forward()
            } catch (_: Exception) {
                null
            }
            ticket.complete(result)
            return result
        }
        val shared = ticket.await(15_000) ?: return forward()
        val result = shared.result ?: return null
        val adapted = adaptDnsResponse(query.dnsPayload, result.first) ?: return forward()
        return adapted to result.second
    }

    // 上游应答接收缓冲按处理线程复用（见 UdpReceiveBuffers）：
    // 原先每条查询新分配 16KB，24 小时挂着白耗
    private val udpBuffers = UdpReceiveBuffers(16384)

    private fun askUdp(payload: ByteArray, upstream: String, sends: Int, waitMs: Int): ByteArray? {
        return try {
            DatagramSocket().use { socket ->
                protect(socket)
                val address = InetAddress.getByName(upstream)
                socket.connect(address, 53)
                val packet = DatagramPacket(payload, payload.size, address, 53)
                repeat(sends) {
                    socket.send(packet)
                    val deadline = android.os.SystemClock.elapsedRealtime() + waitMs
                    while (true) {
                        val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                        if (remaining <= 0) break
                        socket.soTimeout = remaining.toInt().coerceAtLeast(1)
                        val reply = udpBuffers.packet()
                        try {
                            socket.receive(reply)
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                        // 应答拷贝出去：接收缓冲要复用，不能把暂存
                        // 直接交给缓存/合并共享被下一条改写
                        val candidate = reply.data.copyOf(reply.length)
                        if (DnsPacket.isResponseFor(payload, candidate)) {
                            return candidate
                        }
                        // 串话的包：丢掉，在本轮时限内继续等
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * DNS over TCP：2 字节长度前缀 + 报文，读满声明长度才算数。
     * 连接与读共用一个截止时刻：上游滴水慢发时单次读超时
     * 永不触发，不设总时限能把处理线程永久占住。
     */
    private fun forwardTcp(payload: ByteArray, upstream: String): ByteArray? {
        return try {
            val deadlineNanos = System.nanoTime() +
                DnsUpstream.TCP_BUDGET_MS * 1_000_000L
            Socket().use { socket ->
                protect(socket)
                val connectMs = RuleSetUpdate.stepTimeoutMs(
                    deadlineNanos, System.nanoTime(), 3000
                )
                if (connectMs <= 0) return null
                socket.connect(InetSocketAddress(upstream, 53), connectMs)
                val out = socket.getOutputStream()
                out.write(byteArrayOf((payload.size shr 8).toByte(), payload.size.toByte()))
                out.write(payload)
                out.flush()
                val input = socket.getInputStream()
                val header = DnsUpstream.readExactBefore(
                    input, 2, deadlineNanos, { socket.soTimeout = it }
                ) ?: return null
                val length = ((header[0].toInt() and 0xFF) shl 8) or
                    (header[1].toInt() and 0xFF)
                if (length < 12) return null
                val body = DnsUpstream.readExactBefore(
                    input, length, deadlineNanos, { socket.soTimeout = it }
                ) ?: return null
                if (DnsPacket.isResponseFor(payload, body)) body else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun startForegroundWithNotice(restoring: Boolean = false) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "本地通道", NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, LocalVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AnyFREE：WLAN")
            .setContentText(when {
                restoring -> "正在恢复连接…"
                fallback && EnginePrefs.adBlockEnabled(this) -> "临时直连 · 广告拦截已开"
                fallback -> "临时直连 · 广告拦截已关"
                EnginePrefs.adBlockEnabled(this) -> "直连 · 广告拦截已开"
                else -> "直连通道"
            })
            .setSmallIcon(R.drawable.ic_tile_optimize)
            .setContentIntent(openIntent)
            .apply { if (!restoring || repair.pending) addAction(Notification.Action.Builder(null, "关闭", stopIntent).build()) }
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTICE_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTICE_ID, notification)
        }
    }

    companion object {
        internal const val CHANNEL_ID = "anyfree_tunnel"
        private const val NOTICE_ID = 1
        const val ACTION_STOP = "anyfree.tools.wlan.STOP_TUNNEL"
        const val ACTION_START = "anyfree.tools.wlan.START_TUNNEL"
        const val ACTION_RESTART = "anyfree.tools.wlan.RESTART_TUNNEL"
        private const val EXTRA_FALLBACK = "fallback"
        private const val EXTRA_FORCE = "force"
        private const val EXTRA_COMMAND = "command"
        private val commands = GenerationGate()
        private val restartBackoff = TunnelBackoff()
        private var restartCommand: Long? = null

        private fun restoreLostService(app: Context, command: Long) {
            val delay = restartBackoff.nextDelay(android.os.SystemClock.elapsedRealtime())
            if (delay == null) {
                TunnelState.setStatus(EngineStatus.FAILED, "直连多次中断，请检查后台限制")
                AutoOptimize.history.record(RecoveryKind.DIRECT_FAILED)
                return
            }
            TunnelState.setStatus(EngineStatus.STARTING)
            AutoOptimize.history.record(RecoveryKind.DIRECT_REPAIR)
            Handler(Looper.getMainLooper()).postDelayed({
                if (!commands.isCurrent(command) || TunnelState.status.value != EngineStatus.STARTING) return@postDelayed
                val authorized = vpnAuthorized(app)
                if (!ownsLocalRecovery(EnginePrefs.lastEngine(app), authorized, AutoOptimize.deciding.value,
                        SingBoxEngine.status.value, WireGuardEngine.status.value)) {
                    if (!authorized) EnginePrefs.clearLastEngineIf(app, LastEngine.LOCAL)
                    TunnelState.setStatus(EngineStatus.STOPPED)
                    return@postDelayed
                }
                start(app, EnginePrefs.inFallback(app))
                if (TunnelState.status.value == EngineStatus.STARTING) restartCommand = commands.current()
                else AutoOptimize.history.record(RecoveryKind.DIRECT_FAILED)
            }, delay)
        }
        private fun addressBytes(address: String): ByteArray? = runCatching {
            java.net.InetAddress.getByName(address).address
        }.getOrNull()

        // 目的地址判定表存原始字节，与段里的 dstIp 直接 contentEquals
        private val channelDnsAddresses: List<ByteArray> by lazy {
            listOf("10.8.0.1", "fdfe:dcba:9876::1").mapNotNull { addressBytes(it) }
        }
        private val hardcodedDnsAddresses: List<ByteArray> by lazy {
            HardcodedDns.routeAddresses().mapNotNull { addressBytes(it) }
        }

        /**
         * 开启前后台预热判定要用的表：我的规则每条查询都判、必预热；
         * 66 万大表只在内置拦截开着时预热，关着不白占内存。
         * 与建 TUN 并行，第一批查询不再堵在首次加载上。
         */
        internal fun prewarmRules(context: Context) {
            UserRules.prewarmAsync(context)
            if (EnginePrefs.adBlockEnabled(context)) {
                AdBlock.prewarmAsync(context)
            }
        }

        /** 广告拦截开关变了且通道在跑：原地重建，路由集跟着开关走。 */
        fun restartIfRunning(context: Context, force: Boolean = false) {
            if (TunnelState.status.value != EngineStatus.RUNNING) return
            // 已切到全开/WireGuard（本地状态还没来得及变）就别再拉本地
            if (anyEngineActive(SingBoxEngine.status.value) ||
                anyEngineActive(WireGuardEngine.status.value)
            ) return
            // 拦截刚打开时大表可能还没加载过：重建前先预热，
            // 不让重建后第一批查询堵在加载上
            val original = TunnelState.filter.value
            val pending = original.copy(updating = true)
            TunnelState.filter.value = pending
            prewarmRules(context)
            runCatching {
                context.startService(
                    Intent(context, LocalVpnService::class.java).setAction(ACTION_RESTART)
                        .putExtra(EXTRA_COMMAND, commands.current())
                        .putExtra(EXTRA_FORCE, force)
                )
            }.onFailure { TunnelState.filter.compareAndSet(pending, original.copy(updating = false)) }
        }

        fun start(context: Context, fallback: Boolean = false) {
            val command = commands.next()
            prewarmRules(context)
            // 只能开一个 VPN：先关全开和 WireGuard 单独引擎
            SingBoxEngine.stop(context, preserveFailure = fallback)
            WireGuardEngine.stop(context)
            // 先同步置开启中：磁贴/首页连点不会重复启动，状态也不等服务起来才变
            if (TunnelState.status.value != EngineStatus.RUNNING) {
                TunnelState.setStatus(EngineStatus.STARTING)
            }
            // 前台服务启动：开机恢复、后台恢复都靠它，普通 startService 后台会被系统拦。
            // 后台启动被系统拦时如实失败，别永远卡在开启中
            runCatching {
                context.startForegroundService(
                    Intent(context, LocalVpnService::class.java).setAction(ACTION_START).putExtra(EXTRA_FALLBACK, fallback)
                        .putExtra(EXTRA_COMMAND, command)
                )
            }.onFailure {
                if (commands.isCurrent(command) && TunnelState.status.value == EngineStatus.STARTING) {
                    TunnelState.setStatus(EngineStatus.FAILED, "开启失败")
                }
            }
        }

        fun stop(context: Context) {
            // 没在跑就不发：后台发普通 startService 会被系统抛异常，
            // WireGuard 切换时无条件关本地通道正是这个场景
            val status = TunnelState.status.value
            if (status == EngineStatus.FAILED) TunnelState.setStatus(EngineStatus.STOPPED)
            if (status != EngineStatus.RUNNING && status != EngineStatus.STARTING) return
            val command = commands.invalidate()
            EnginePrefs.clearLastEngineIf(context, LastEngine.LOCAL)
            runCatching {
                context.startService(
                    Intent(context, LocalVpnService::class.java).setAction(ACTION_STOP)
                        .putExtra(EXTRA_COMMAND, command)
                )
            }.onFailure {
                if (commands.isCurrent(command)) {
                    runCatching { context.stopService(Intent(context, LocalVpnService::class.java)) }
                    TunnelState.setStatus(EngineStatus.STOPPED)
                }
            }
        }
    }
}
