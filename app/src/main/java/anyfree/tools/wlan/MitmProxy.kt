package anyfree.tools.wlan

import android.content.Context
import anyfree.tools.core.Decision
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 本地 MITM 代理（127.0.0.1:8899）。
 * CONNECT 到固定/支付域名：盲隧道不解密。其他域名：用本地 CA 叶子证书
 * 解密一层，按 core 规则匹配 URL 路径，命中回 204，不命中转发源站。
 * 明文 HTTP：按 URL 规则拦截或转发源站。请求/响应体按
 * Content-Length/chunked 完整搬运（见 HttpProxy），一条连接一个请求。
 * 未接 TUN 分流（需 tun2socks 把流量引进来），当前可手动设 WiFi 代理验证。
 */

/**
 * 代理活动连接登记表：stop 时把已建立的客户端/上游连接一起关掉，
 * 不然关的只是监听口，长隧道会一直活着继续转发。
 */
internal class ActiveSockets {
    private val set = ConcurrentHashMap.newKeySet<Closeable>()

    fun register(socket: Closeable) { set.add(socket) }
    fun unregister(socket: Closeable) { set.remove(socket) }
    fun size(): Int = set.size

    /** 关掉并清空当前全部连接，返回关了几个；重复调用无副作用。 */
    fun closeAll(): Int {
        val snapshot = set.toList()
        set.removeAll(snapshot.toSet())
        snapshot.forEach { runCatching { it.close() } }
        return snapshot.size
    }
}

/**
 * 盲隧道空闲判定：双向都无数据满 idleMs 就收（原双向无读超时，
 * 一边先断/对端假死时另一边永久堵着占连接槽，64 条占满代理就死了）；
 * 一边先 EOF 后给另一边 graceMs 把剩余数据发完，期间仍有数据流动则顺延，
 * 不截断正在传的。时间由调用方传入（单调时钟毫秒），可单测。
 */
internal class TunnelIdle(
    private val idleMs: Long = 300_000,
    private val graceMs: Long = 10_000,
    startMs: Long
) {
    @Volatile private var lastActivityMs = startMs
    @Volatile private var eofMs = 0L

    fun onActivity(nowMs: Long) { lastActivityMs = nowMs }
    fun onEof(nowMs: Long) { if (eofMs == 0L) eofMs = nowMs }

    fun shouldClose(nowMs: Long): Boolean =
        if (eofMs != 0L) nowMs - maxOf(eofMs, lastActivityMs) >= graceMs
        else nowMs - lastActivityMs >= idleMs
}

/**
 * 报文头/TLS 握手阶段的总时限：单次读超时 30 秒挡不住滴水慢发
 * （每 29 秒给一字节，64KB 的头能读几年，占着 64 条连接槽不放）。
 * 头和握手本该一口气到，给整段一个截止时刻，到点关 socket 把堵住的
 * read 顶出来。正文不套这个：大文件和流式响应合法地慢，认进展下限
 * （见 BodyProgressGuard）。
 * finish 与到期二选一原子认领，正常走完后看门狗绝不误关后续正文。
 */
internal class PhaseDeadline(timeoutMs: Long, onExpire: () -> Unit) {
    private val claimed = AtomicBoolean(false)

    @Volatile var expired = false
        private set

    private val future = scheduler.schedule({
        if (claimed.compareAndSet(false, true)) {
            expired = true
            runCatching { onExpire() }
        }
    }, timeoutMs, TimeUnit.MILLISECONDS)

    fun finish() {
        claimed.compareAndSet(false, true)
        future.cancel(false)
    }

    companion object {
        private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "mitm-deadline").apply { isDaemon = true }
        }
    }
}

/** IP 字面量（IPv4 四段数字 / 含冒号的 IPv6）；域名返回 false。 */
internal fun isIpLiteral(host: String): Boolean {
    if (':' in host) return true
    val parts = host.split('.')
    return parts.size == 4 && parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
            (part.length == 1 || part[0] != '0') && part.toInt() <= 255
    }
}

/** SNI 只发域名；IP 目标不发 SNI，但证书仍按 IP SAN 校验（见 intercept）。 */
internal fun sniHostOrNull(host: String): String? = if (isIpLiteral(host)) null else host

object MitmProxy {
    const val PORT = 8899
    val running = MutableStateFlow(false)
    val blockedCount = MutableStateFlow(0)
    val lastEvent = MutableStateFlow("")
    @Volatile private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    // 启停代次+starting 标记：running 是绑上端口后才置的，
    // 只看它连点两次会起两个监听、后绑的失败还把状态写成开不了
    private val generation = GenerationGate()
    private var starting = false
    private val active = ActiveSockets()
    private val activeClients = AtomicInteger(0)

    /** 同时最多这么多条连接，防别的 app 狂连把线程池撑爆。 */
    private const val MAX_ACTIVE = 64

    /** 客户端报文头、TLS 握手整段时限（见 PhaseDeadline）。 */
    private const val HEAD_TIMEOUT_MS = 30_000L

    /** 源站响应头整段时限：首字节原先就最多等 30 秒读超时，再给一倍余量。 */
    private const val RESPONSE_HEAD_TIMEOUT_MS = 60_000L

    /** 上游域名解析封顶等待：正常解析远用不满，假死就按连不上报。 */
    private const val RESOLVE_TIMEOUT_MS = 5_000L

    // 上游解析单独一份有界通道，名额与连接槽对齐：解析真卡死时
    // 卡住的线程封顶 64 条，后续请求立刻按连不上返回，不再堆线程；
    // 与节点测速/查 DNS 的通道分开，浏览不饿死测速、测速不饿死浏览
    private val upstreamResolver = NetTools.BoundedCall(maxConcurrent = MAX_ACTIVE)

    /**
     * 给上游连接解析主机：IP 字面量不查 DNS、直接用，不占名额；
     * 域名走有界通道封顶等待。原先三处上游都把域名直接喂
     * InetSocketAddress 现解析，连接超时和阶段时限都管不着解析
     * 这一步（关 socket 也顶不出堵在解析器里的线程）：DNS 假死
     * 时 64 条连接槽全堵在解析里远超各自时限，关代理也放不出来，
     * 之后每条新请求再堆一条解析线程。解析结果保留原主机名，
     * 解密转发的证书按名校验不受影响。
     */
    internal fun resolveUpstream(
        host: String,
        timeoutMs: Long = RESOLVE_TIMEOUT_MS,
        bounded: NetTools.BoundedCall = upstreamResolver,
        resolve: (String) -> InetAddress? = { InetAddress.getByName(it) }
    ): InetAddress? {
        val clean = host.trim()
        if (clean.isEmpty()) return null
        if (isIpLiteral(clean)) {
            return runCatching { InetAddress.getByName(clean) }.getOrNull()
        }
        return bounded.run(timeoutMs) { resolve(clean) }
    }

    /** 给 [block] 套整段时限，到点关 [socket] 顶出堵住的读写。 */
    internal fun <T> withPhaseDeadline(
        timeoutMs: Long, socket: Closeable, block: (PhaseDeadline) -> T
    ): T {
        val deadline = PhaseDeadline(timeoutMs) { socket.close() }
        try {
            return block(deadline)
        } finally {
            deadline.finish()
        }
    }

    fun start(context: Context) {
        val gen: Long
        synchronized(this) {
            if (running.value || starting) return
            starting = true
            gen = generation.next()
        }
        val app = context.applicationContext
        // 66 万表首次加载要读 13MB、我的规则判定排在每条请求
        // 最前面：代理一开就后台预热，别让第一个 CONNECT 等在加载上
        AdBlock.prewarmAsync(app)
        UserRules.prewarmAsync(app)
        pool.execute {
            runCatching {
                val ss = ServerSocket(PORT, 50, java.net.InetAddress.getByName("127.0.0.1"))
                synchronized(this) {
                    if (!generation.isCurrent(gen)) {
                        // 绑定期间已被关掉：不许自己重开
                        runCatching { ss.close() }; return@execute
                    }
                    server = ss; starting = false; running.value = true
                }
                lastEvent.value = "代理已开"
                while (!ss.isClosed) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    if (!generation.isCurrent(gen) || activeClients.get() >= MAX_ACTIVE) {
                        runCatching { client.close() }
                        if (!generation.isCurrent(gen)) break else continue
                    }
                    active.register(client); activeClients.incrementAndGet()
                    // 登记与 stop 的全关竞态：stop 没看见这条时靠复查关掉
                    if (!generation.isCurrent(gen)) {
                        active.unregister(client); activeClients.decrementAndGet()
                        runCatching { client.close() }; break
                    }
                    pool.execute { handle(app, client, gen) }
                }
            }.onFailure {
                if (generation.isCurrent(gen)) lastEvent.value = "代理开不了"
            }
            // 只清自己这一代的状态，别把关后重开的新一代写成已关
            synchronized(this) {
                if (generation.isCurrent(gen)) {
                    starting = false; running.value = false; server = null
                }
            }
        }
    }

    fun stop() {
        synchronized(this) {
            generation.invalidate()
            starting = false
            runCatching { server?.close() }; server = null; running.value = false
        }
        // 已建立的隧道/转发一起断，关了就是真关
        active.closeAll()
    }

    /** 上游连接登记：stop 时一并关；登记时这一代已被关就当场关掉。 */
    private fun <T : Socket> track(socket: T, gen: Long): T {
        active.register(socket)
        if (!generation.isCurrent(gen)) runCatching { socket.close() }
        return socket
    }

    private fun handle(context: Context, client: Socket, gen: Long) {
        // 读超时/时限关连接/对端断开都是常态，收在这里别让线程带栈死掉
        try { client.use { c ->
            runCatching { c.soTimeout = 30_000 }
            // 头逐字节读原始流不预读，体和 TLS ClientHello 都不会被吞
            // （安卓 SSLSocketFactory 没有“已消费流”重载，不能先缓冲再交接）
            val input = c.getInputStream()
            val head = withPhaseDeadline(HEAD_TIMEOUT_MS, c) {
                HttpProxy.readHead(input)
            } ?: return
            if (head.method == "CONNECT") {
                val (host, port) = HttpProxy.parseAuthority(head.target, 443) ?: return
                when (HttpsFilter.decide(context, host).decision) {
                    Decision.BLOCK -> {
                        blockedCount.update { it + 1 }; BlockStats.record(context); lastEvent.value = "已拦截 $host"
                        c.getOutputStream().write("HTTP/1.1 403 Blocked\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    }
                    Decision.TUNNEL_ONLY -> tunnel(c, input, host, port, gen) // 固定/支付：不解密
                    else -> intercept(context, c, input, host, port, gen)
                }
            } else {
                forwardPlain(context, c, input, head, gen)
            }
        } } catch (_: Exception) {
        } finally { active.unregister(client); activeClients.decrementAndGet() }
    }

    /** 明文 HTTP：命中规则回 204，否则连源站完整转发请求与响应。 */
    private fun forwardPlain(context: Context, client: Socket, input: InputStream, head: HttpProxy.Head, gen: Long) {
        val target = HttpProxy.parseTarget(head)
        if (target == null) {
            reply(client, 400, "Bad Request"); return
        }
        val path = target.pathQuery.substringBefore('?')
        if (HttpsFilter.decide(context, target.host, path).decision == Decision.BLOCK) {
            blockedCount.update { it + 1 }; BlockStats.record(context); lastEvent.value = "已拦截 ${target.host}$path"
            client.getOutputStream().write(
                "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val upstream = track(Socket(), gen)
        runCatching {
            // 先有界解析再连：域名直喂 InetSocketAddress 时解析
            // 不受连接超时管，DNS 假死能把连接槽堵死（见 resolveUpstream）
            val address = resolveUpstream(target.host) ?: error("解析不了")
            upstream.connect(InetSocketAddress(address, target.port), 10_000)
            upstream.soTimeout = 30_000
        }.onFailure {
            lastEvent.value = "连不上 ${target.host}"
            active.unregister(upstream); runCatching { upstream.close() }
            reply(client, 502, "Bad Gateway"); return
        }
        try {
            upstream.use { up ->
                exchange(input, client.getOutputStream(), head, target,
                    up.getInputStream(), up.getOutputStream(), up)
            }
        } finally { active.unregister(upstream) }
    }

    /**
     * 把一个已读头的请求转发到上游并把响应搬回客户端。
     * 明文与解密后的 HTTPS 共用；上游失败回 502（响应头还没发时）。
     */
    private fun exchange(
        clientInput: InputStream, clientOutput: OutputStream,
        head: HttpProxy.Head, target: HttpProxy.Target,
        upstreamInput: InputStream, upstreamOutput: OutputStream,
        upstreamSocket: Closeable
    ) {
        // 响应头一旦发给客户端就不能再补 502：原先正文搬一半失败
        // （源站截断/滴水被断）会把 502 状态行当正文字节塞进去，
        // 客户端拿到的是拼坏的响应；已开始就只断连接如实截断
        var responseStarted = false
        runCatching {
            upstreamOutput.write(HttpProxy.forwardRequestHead(head, target))
            upstreamOutput.flush()
            // 正文进展下限（见 BodyProgressGuard）：请求/响应各一份，
            // 滴水占槽的一方被断，另一方不受牵连
            HttpProxy.copyBody(
                clientInput, upstreamOutput, head, isResponse = false,
                guard = BodyProgressGuard()
            )
            // 只关上游：客户端还活着，能收到下面的 502 而不是干等
            val responseHead = withPhaseDeadline(RESPONSE_HEAD_TIMEOUT_MS, upstreamSocket) {
                HttpProxy.readHead(upstreamInput)
            } ?: error("源站没回响应")
            clientOutput.write(HttpProxy.forwardResponseHead(responseHead))
            clientOutput.flush()
            responseStarted = true
            HttpProxy.copyBody(
                upstreamInput, clientOutput, responseHead, isResponse = true,
                noBody = HttpProxy.responseHasNoBody(head.method, responseHead.statusCode),
                guard = BodyProgressGuard()
            )
        }.onFailure {
            lastEvent.value = "转发失败 ${target.host}"
            runCatching {
                if (!responseStarted) {
                    clientOutput.write(
                        "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
                clientOutput.flush()
            }
        }
    }

    private fun reply(client: Socket, code: Int, text: String) {
        runCatching {
            client.getOutputStream().write(
                "HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            client.getOutputStream().flush()
        }
    }

    private fun tunnel(client: Socket, clientInput: InputStream, host: String, port: Int, gen: Long) {
        val upstream = track(Socket(), gen)
        runCatching {
            val address = resolveUpstream(host) ?: error("解析不了")
            upstream.connect(InetSocketAddress(address, port), 10_000)
        }
            .onFailure {
                lastEvent.value = "连不上 $host"
                active.unregister(upstream); runCatching { upstream.close() }
                reply(client, 502, "Bad Gateway"); return
            }
        try {
            upstream.use { up ->
                // 读超时只作空闲巡检节拍：双向无数据 5 分钟才收（见 TunnelIdle），
                // 活跃长连接不受影响；keepAlive 帮系统探假死对端
                runCatching { client.soTimeout = 30_000; client.keepAlive = true }
                runCatching { up.soTimeout = 30_000; up.keepAlive = true }
                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                val idle = TunnelIdle(startMs = nowMs())
                val closeBoth: () -> Unit = {
                    runCatching { client.close() }; runCatching { up.close() }
                }
                val t = Thread {
                    relay(up.getInputStream(), client.getOutputStream(), idle, closeBoth) {
                        runCatching { client.shutdownOutput() }
                    }
                }
                t.isDaemon = true; t.start()
                relay(clientInput, up.getOutputStream(), idle, closeBoth) {
                    runCatching { up.shutdownOutput() }
                }
                // 客户端先半关时等上游把剩余数据发完再收尾，不截断
                runCatching { t.join(5_000) }
            }
        } finally { active.unregister(upstream) }
    }

    private fun intercept(context: Context, client: Socket, clientInput: InputStream, host: String, port: Int, gen: Long) {
        val ctx = HttpsFilter.sslContextFor(context, host)
        if (ctx == null) { tunnel(client, clientInput, host, port, gen); return }
        client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
        client.getOutputStream().flush()
        // clientInput 只逐字节读了 CONNECT 头，ClientHello 还完整在 socket 里
        val tls = ctx.socketFactory.createSocket(client, host, port, true) as SSLSocket
        tls.useClientMode = false // 服务端模式：用本地 CA 叶子证书应答
        var handshakeFailed = false
        var headExpired = false
        // 握手+解密后的请求头整段一个时限，滴水 ClientHello 同样占槽
        val head = withPhaseDeadline(HEAD_TIMEOUT_MS, client) { deadline ->
            runCatching { tls.startHandshake() }.onFailure { handshakeFailed = true }
            headExpired = deadline.expired
            if (handshakeFailed) null else HttpProxy.readHead(tls.inputStream)
        }
        if (handshakeFailed) {
            // 对方不信任用户 CA / 固定：如实记录，连接已断无法回退；
            // 时限关掉的不算不信任，别误报
            lastEvent.value = if (headExpired) "$host 响应太慢，已断开" else "$host 不信任证书，已放行"
            return
        }
        val tlsInput = tls.inputStream
        head ?: return
        val target = HttpProxy.Target(host, port, head.target.ifEmpty { "/" })
        val path = target.pathQuery.substringBefore('?')
        if (HttpsFilter.decide(context, host, path).decision == Decision.BLOCK) {
            blockedCount.update { it + 1 }; BlockStats.record(context); lastEvent.value = "已拦截 $host$path"
            tls.outputStream.write(
                "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            tls.outputStream.flush(); return
        }
        val upstream = track(SSLSocketFactory.getDefault().createSocket() as SSLSocket, gen)
        // 解析先有界做完再进阶段时限：时限关 socket 顶不出堵在
        // 解析器里的线程，解析本身靠 resolveUpstream 封顶
        runCatching {
            val address = resolveUpstream(host) ?: error("解析不了")
            // 连接+握手整段时限：connect 的 10 秒管不到握手滴水
            withPhaseDeadline(HEAD_TIMEOUT_MS, upstream) {
                // 上游必须验源站证书，解密层不能把假源站放进来：
                // 域名发 SNI+按名校验；IP 目标不发 SNI，但仍按证书 IP SAN 校验，
                // 原先 IP 目标整段跳过校验，假源站拿任意证书就能冒充。
                // address 保留原主机名，按名校验照常认域名不认 IP
                val params = upstream.sslParameters
                sniHostOrNull(host)?.let {
                    params.serverNames = listOf(javax.net.ssl.SNIHostName(it))
                }
                params.endpointIdentificationAlgorithm = "HTTPS"
                upstream.sslParameters = params
                upstream.connect(InetSocketAddress(address, port), 10_000)
                upstream.soTimeout = 30_000
                upstream.startHandshake()
            }
        }.onFailure {
            lastEvent.value = "连不上 $host"
            runCatching {
                tls.outputStream.write(
                    "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                tls.outputStream.flush()
            }
            active.unregister(upstream); runCatching { upstream.close() }
            return
        }
        try {
            upstream.use { up ->
                exchange(tlsInput, tls.outputStream, head, target,
                    up.inputStream, up.outputStream, up)
            }
        } finally { active.unregister(upstream) }
    }

    internal fun nowMs(): Long = System.nanoTime() / 1_000_000

    internal fun relay(
        input: InputStream, output: OutputStream,
        idle: TunnelIdle, closeBoth: () -> Unit, onEof: () -> Unit
    ) {
        val buf = ByteArray(16384)
        while (true) {
            val n = try {
                input.read(buf)
            } catch (e: SocketTimeoutException) {
                // 只是这一向暂时没数据：双向都空闲够久才整条收，
                // 关两端把堵在另一向 read 的线程一起放出来
                if (idle.shouldClose(nowMs())) { closeBoth(); break }
                continue
            } catch (e: Exception) {
                break
            }
            if (n < 0) break
            idle.onActivity(nowMs())
            try {
                output.write(buf, 0, n); output.flush()
            } catch (e: Exception) {
                break
            }
        }
        idle.onEof(nowMs())
        runCatching { output.flush() }
        // 一边读完只半关对端写方向，另一边还能把剩余数据发完
        onEof()
    }
}
