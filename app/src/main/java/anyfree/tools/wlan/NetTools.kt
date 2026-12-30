package anyfree.tools.wlan

import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 局域网工具：谁在连、延迟、DNS 解析。
 * 只探自己所在的局域网网段；探不到就如实说探不到，不编设备名。
 */
data class LanDevice(val ip: String, val latencyMs: Int, val tag: String = "")

data class DnsLookup(val domain: String, val addresses: List<String>, val latencyMs: Int)

/** 路由追踪的一跳：ip 为 null 表示这一跳没回话（星号），reached 表示已到目标。 */
data class TraceHop(val ttl: Int, val ip: String?, val latencyMs: Int?, val reached: Boolean)

object NetTools {

    /** 本机 IP 所在 /24 的全部主机地址（不含网络号和广播）。纯函数。 */
    fun subnetHosts(ip: String): List<String> {
        val parts = ip.split(".").map { it.toIntOrNull() ?: return emptyList() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return emptyList()
        if (parts[0] == 0 || parts[0] == 127) return emptyList()
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        return (1..254).map { "$prefix.$it" }
    }

    fun isValidDomain(text: String): Boolean {
        val domain = text.trim().trimEnd('.')
        if (domain.length !in 3..253 || !domain.contains('.')) return false
        return domain.split('.').all { label ->
            label.length in 1..63 &&
                label.all { it.isLetterOrDigit() || it == '-' } &&
                !label.startsWith('-') && !label.endsWith('-')
        } && domain.substringAfterLast('.').any { it.isLetter() }
    }

    /** 解析 ping 输出里的平均延迟（ms），没有就 null。纯函数。 */
    fun parsePingAvgMs(output: String): Int? {
        // rtt min/avg/max/mdev = 1.234/2.345/3.456/0.111 ms
        val stats = Regex("""=\s*[\d.]+/([\d.]+)/""").find(output)
        if (stats != null) return stats.groupValues[1].toDoubleOrNull()?.toInt()
        val times = Regex("""time[=<]([\d.]+)\s*ms""").findAll(output)
            .mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()
        return if (times.isEmpty()) null else (times.average()).toInt()
    }

    /**
     * 并行扫一遍本机网段。先 ICMP/echo 探活，不通再试 80/443，
     * 手机、电视这类只开网页端口的也能找出来。阻塞调用，放 IO 线程。
     */
    fun scanLan(selfIp: String, gatewayIp: String?): List<LanDevice> {
        val hosts = subnetHosts(selfIp)
        if (hosts.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(64) { r ->
            Thread(r, "lan-scan").apply { isDaemon = true }
        }
        try {
            val futures = hosts.map { host ->
                pool.submit(Callable {
                    val start = System.nanoTime()
                    val alive = runCatching {
                        InetAddress.getByName(host).isReachable(300)
                    }.getOrDefault(false) || tcpOpen(host, 80, 250) || tcpOpen(host, 443, 250)
                    if (!alive) null else LanDevice(
                        ip = host,
                        latencyMs = ((System.nanoTime() - start) / 1_000_000).toInt(),
                        tag = when (host) {
                            selfIp -> "本机"
                            gatewayIp -> "路由器"
                            else -> ""
                        }
                    )
                })
            }
            // 254 台共用一个截止时刻：原先逐台各等 10 秒，排在
            // 前面的主机探活挂住（isReachable 在个别 ROM 上不守
            // 超时）时，后面每台再叠等一轮，「扫描中」能挂几十
            // 分钟。正常一台最多探 800ms、64 并行四波约 3 秒，
            // 10 秒总预算足够；到点没回来的取消掉，已扫到的照常报。
            val deadlineNanos = System.nanoTime() +
                TimeUnit.SECONDS.toNanos(10)
            return collectUntilDeadline(futures, deadlineNanos)
                .filterNotNull()
                .sortedBy { it.ip.substringAfterLast('.').toIntOrNull() ?: 0 }
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * 按原顺序收并行结果，全部共用一个截止时刻：到点没完成的
     * 取消掉记 null，已完成的哪怕过了截止时刻也照常拿（见
     * HealthCheck.awaitUntil）。调用线程被中断就停收：剩下的
     * 未完成取消、已完成的保留，中断标记留给调用方。
     */
    internal fun <T> collectUntilDeadline(
        futures: List<java.util.concurrent.Future<T>>,
        deadlineNanos: Long
    ): List<T?> {
        val results = ArrayList<T?>(futures.size)
        for ((index, future) in futures.withIndex()) {
            if (Thread.currentThread().isInterrupted) {
                for (rest in futures.subList(index, futures.size)) {
                    if (!rest.isDone) rest.cancel(true)
                    results += if (rest.isDone && !rest.isCancelled) {
                        runCatching { rest.get() }.getOrNull()
                    } else {
                        null
                    }
                }
                break
            }
            results += HealthCheck.awaitUntil(future, deadlineNanos)
        }
        return results
    }

    /** IPv6 字面量校验（纯函数）：:: 压缩至多一次，尾段可为 IPv4。 */
    fun isValidIpv6(text: String): Boolean {
        val s = text.trim()
        if (':' !in s || s.any { it !in "0123456789abcdefABCDEF:." }) return false
        if (s.count { it == ':' } < 2) return false
        val halves = s.split("::")
        if (halves.size > 2) return false
        fun groups(part: String): Int? {
            if (part.isEmpty()) return 0
            val items = part.split(":")
            var count = 0
            for ((i, item) in items.withIndex()) {
                if (item.isEmpty()) return null
                if ('.' in item) {
                    if (i != items.lastIndex || !isValidIpv4(item)) return null
                    count += 2
                } else {
                    if (item.length > 4 || item.any { it !in "0123456789abcdefABCDEF" }) return null
                    count += 1
                }
            }
            return count
        }
        val left = groups(halves[0]) ?: return false
        if (halves.size == 1) return left == 8
        val right = groups(halves[1]) ?: return false
        return left + right < 8
    }

    /** ping 命令选择（纯函数）：IPv6 优先 ping6，没有就 ping -6。 */
    fun pingCommand(host: String, hasPing6: Boolean): List<String> {
        val base = when {
            ':' !in host -> listOf("/system/bin/ping")
            hasPing6 -> listOf("/system/bin/ping6")
            else -> listOf("/system/bin/ping", "-6")
        }
        return base + listOf("-n", "-c", "3", "-W", "2", host)
    }

    internal data class ProcessOutput(val text: String, val cancelled: Boolean)

    /**
     * 有界读子进程输出：原先直接在调用线程逐行读，ping 卡在域名解析
     * （-W 只管等回包、管不了解析）时读就永久堵住，路由追踪点「停下」
     * 也停不下来、整页锁死；pingMs 的 waitFor 被取消打断后 runCatching
     * 还会吞掉中断、接着去跑 TCP 探测，节点测速取消了线程还活着。
     * 现读放守护线程，调用线程按时限/取消轮询：超时、取消、命中停读行、
     * 输出超封顶都走 onAbort 杀进程收尾。cancelled 只认调用方取消或
     * 线程中断（中断标记恢复给调用方），超时不算取消。
     */
    internal fun readProcessOutput(
        input: InputStream,
        timeoutMs: Long,
        shouldContinue: () -> Boolean = { true },
        stopWhenLine: (String) -> Boolean = { false },
        onAbort: () -> Unit = {}
    ): ProcessOutput {
        val text = StringBuilder()
        val done = AtomicBoolean(false)
        val stopHit = AtomicBoolean(false)
        val reader = Thread {
            try {
                input.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        synchronized(text) {
                            if (text.length <= 65_536) text.appendLine(line)
                        }
                        if (stopWhenLine(line) ||
                            synchronized(text) { text.length } > 65_536
                        ) {
                            stopHit.set(true)
                            break
                        }
                    }
                }
            } catch (_: Exception) {
                // 进程被杀后流断开是正常收尾，已读部分照用
            } finally {
                done.set(true)
            }
        }.apply { isDaemon = true; name = "ping-reader"; start() }

        var cancelled = false
        val deadline = System.nanoTime() +
            TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        try {
            while (!done.get() && !stopHit.get()) {
                if (!shouldContinue()) {
                    cancelled = true
                    break
                }
                if (System.nanoTime() >= deadline) break
                reader.join(50)
            }
        } catch (_: InterruptedException) {
            cancelled = true
            Thread.currentThread().interrupt()
        }
        if (!done.get()) {
            runCatching { onAbort() }
            // 杀进程后流应断开；等一小会儿收尾，等不到也不堵调用方
            // （读线程是守护线程，流真断了自己就退）
            try {
                reader.join(500)
            } catch (_: InterruptedException) {
                cancelled = true
                Thread.currentThread().interrupt()
            }
        }
        return ProcessOutput(synchronized(text) { text.toString() }, cancelled)
    }

    /** ping 一个地址 3 次取平均；系统没 ping 就退回 TCP 连 443/80/53 估。阻塞调用。 */
    fun pingMs(host: String): Int? {
        val process = runCatching {
            ProcessBuilder(pingCommand(host, File("/system/bin/ping6").canExecute()))
                .redirectErrorStream(true).start()
        }.getOrNull()
        val output = process?.let { proc ->
            val read = readProcessOutput(
                proc.inputStream,
                timeoutMs = 8_000,
                shouldContinue = { !Thread.currentThread().isInterrupted },
                onAbort = { proc.destroyForcibly() }
            )
            // 被取消就真停：不接着跑 TCP 探测占着线程
            if (read.cancelled) {
                runCatching { proc.destroyForcibly() }
                return null
            }
            runCatching {
                if (!proc.waitFor(1, TimeUnit.SECONDS)) proc.destroyForcibly()
            }
            read.text
        }
        output?.let { parsePingAvgMs(it)?.let { ms -> return ms } }
        // ping 不通不等于没网（很多服务器不回 ICMP），TCP 连通也算活着。
        // 域名只解析一次、三端口共用：原先每端口 InetSocketAddress
        // 现解析，解析卡住时连接超时管不着它，节点测速一波取消后
        // 线程还堵在解析里，再点一波又堆 32 条。解析走有界通道
        // （见 resolveForTcp），延迟也只算连接本身，与 ping 平均同口径
        if (Thread.currentThread().isInterrupted) return null
        val address = resolveForTcp(host, 3_000) ?: return null
        for (port in listOf(443, 80, 53)) {
            if (Thread.currentThread().isInterrupted) return null
            val start = System.nanoTime()
            if (tcpOpen(address, port, 1500)) {
                return ((System.nanoTime() - start) / 1_000_000).toInt()
            }
        }
        return null
    }

    /**
     * 给没有超时参数的阻塞调用套截止时刻：活放守护线程做，
     * 调用方等满 [timeoutMs] 就按失败返回。系统解析器卡住时
     * （DNS 服务器假死、通道刚断）getAllByName 能堵几十秒
     * 甚至更久，原先路由器页「查中」就一直锁着、按钮点不动。
     * 在途封顶 [maxConcurrent] 条且名额由干活线程自己归还：
     * 超时返回后卡住的线程还占着名额，连点也堆不出新线程；
     * 名额满时新调用立刻失败，不排队。调用方被中断同样立刻
     * 返回并保留中断标记。纯逻辑，可单测。
     */
    internal class BoundedCall(private val maxConcurrent: Int = 2) {
        private val permits = Semaphore(maxConcurrent)

        fun <T> run(timeoutMs: Long, block: () -> T?): T? {
            if (!permits.tryAcquire()) return null
            val result = AtomicReference<T?>()
            val worker = Thread {
                try {
                    result.set(runCatching(block).getOrNull())
                } finally {
                    permits.release()
                }
            }.apply { isDaemon = true; name = "bounded-call" }
            try {
                worker.start()
            } catch (_: Exception) {
                permits.release()
                return null
            }
            try {
                worker.join(timeoutMs.coerceAtLeast(0))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            // join 成功返回才有 happens-before，结果读得到；
            // 还活着就是超时，结果作废不回半截
            return if (worker.isAlive) null else result.get()
        }
    }

    private val resolver = BoundedCall()

    // TCP 探测的域名解析单独一份有界通道：节点测速一波并行 32 个，
    // 名额与之对齐；解析真卡死时卡住的线程封顶 32 条，后续测速
    // 立刻按测不通返回，不再一波波堆新线程。查 DNS 的 resolver
    // 名额只有 2，共用会把并行测速饿死，所以分开。
    private val tcpResolver = BoundedCall(maxConcurrent = 32)

    /**
     * 给 TCP 探测解析主机：IP 字面量不查 DNS、直接用，不占名额
     * （局域网扫描 254 台全是字面量）；域名走 [tcpResolver] 封顶
     * 等待，解析卡住到时返回 null，调用方按测不通处理。
     */
    internal fun resolveForTcp(
        host: String,
        timeoutMs: Long,
        bounded: BoundedCall = tcpResolver,
        resolve: (String) -> InetAddress? = { InetAddress.getByName(it) }
    ): InetAddress? {
        val clean = host.trim()
        if (isValidIpv4(clean) || isValidIpv6(clean)) {
            return runCatching { InetAddress.getByName(clean) }.getOrNull()
        }
        return bounded.run(timeoutMs) { resolve(clean) }
    }

    /**
     * 用当前网络的 DNS 解析域名（开着通道时就是通道的答案）。
     * 阻塞调用，6 秒封顶：解析器卡死按解析失败报，不锁界面；
     * 自检整路 7 秒预算也装得下。
     */
    fun lookup(domain: String, timeoutMs: Long = 6_000): DnsLookup? {
        val clean = domain.trim().trimEnd('.')
        if (!isValidDomain(clean)) return null
        val start = System.nanoTime()
        val addresses = resolver.run(timeoutMs) {
            InetAddress.getAllByName(clean).map { it.hostAddress ?: "" }
                .filter { it.isNotEmpty() }
        } ?: return null
        if (addresses.isEmpty()) return null
        return DnsLookup(
            domain = clean,
            addresses = addresses.distinct(),
            latencyMs = ((System.nanoTime() - start) / 1_000_000).toInt()
        )
    }

    fun isValidIpv4(text: String): Boolean {
        val parts = text.trim().split(".")
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.all { it.isDigit() } &&
                (part.length == 1 || !part.startsWith("0")) &&
                (part.toIntOrNull() ?: -1) in 0..255
        }
    }

    /**
     * 解析一跳 ping 的输出。纯函数。
     * 中间路由器回 "From x.x.x.x ... Time to live exceeded"（没有 time=，
     * 延迟只能用整次调用耗时估，调用方传入 elapsedMs）；
     * 到达目标回 "64 bytes from x.x.x.x: ... time=12.3 ms"。
     * 没回话或不可达返回 ip=null 的星号跳，不编地址。
     */
    fun parseTraceHop(ttl: Int, output: String, elapsedMs: Int): TraceHop {
        val reply = Regex("""bytes from ([\d.]+)[:\s].*?time[=<]([\d.]+)\s*ms""")
            .find(output)
        if (reply != null && isValidIpv4(reply.groupValues[1])) {
            return TraceHop(
                ttl = ttl,
                ip = reply.groupValues[1],
                latencyMs = reply.groupValues[2].toDoubleOrNull()?.toInt() ?: elapsedMs,
                reached = true
            )
        }
        val exceeded = Regex("""[Ff]rom ([\d.]+)\b[^\n]*[Tt]ime to live exceeded""")
            .find(output)
        if (exceeded != null && isValidIpv4(exceeded.groupValues[1])) {
            // elapsed 贴着 1 秒超时说明多半是等满了才拿到输出，不是真往返，不报假数字
            val latency = if (elapsedMs in 0..900) elapsedMs else null
            return TraceHop(ttl, exceeded.groupValues[1], latency, reached = false)
        }
        return TraceHop(ttl, null, null, reached = false)
    }

    /**
     * 逐跳追踪到目标的路径：TTL 从 1 往上，每跳 ping 一次。
     * 到达目标、或连续 5 跳没回话（后面多半被防火墙挡了）就停。
     * 每跳一出来就回调，界面可以逐行长出来，不用干等全程。
     * 阻塞调用，放 IO 线程；目标不合法返回空表。
     */
    fun traceroute(
        host: String,
        maxHops: Int = 20,
        shouldContinue: () -> Boolean = { true },
        onHop: (TraceHop) -> Unit = {}
    ): List<TraceHop> {
        val target = host.trim().trimEnd('.')
        // ProcessBuilder 不走 shell，但以 - 开头的参数会被 ping 当选项，必须挡
        if (!isValidDomain(target) && !isValidIpv4(target)) return emptyList()
        val hops = mutableListOf<TraceHop>()
        var silentStreak = 0
        for (ttl in 1..maxHops.coerceIn(1, 64)) {
            if (!shouldContinue()) break
            val start = System.nanoTime()
            var cancelled = false
            val output = runCatching {
                val process = ProcessBuilder(
                    "/system/bin/ping", "-c", "1", "-W", "1", "-t", ttl.toString(), target
                ).redirectErrorStream(true).start()
                // 逐行读，命中应答行立刻停：ping 收到 ICMP 错误不算回包，
                // 不停它会等满超时，耗时就不是这一跳的真往返了。
                // 每跳封顶 3 秒（-W 1 秒等回包 + 解析余量）：解析卡住
                // 也不永久堵，点「停下」立刻杀进程真停
                val read = readProcessOutput(
                    process.inputStream,
                    timeoutMs = 3_000,
                    shouldContinue = shouldContinue,
                    stopWhenLine = { line ->
                        line.contains("Time to live exceeded") ||
                            line.contains("bytes from")
                    },
                    onAbort = { process.destroyForcibly() }
                )
                cancelled = read.cancelled
                if (!cancelled) {
                    process.destroy()
                    if (!process.waitFor(1, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                    }
                }
                read.text
            }.getOrDefault("")
            // 中途停下这一跳没测完，不记成没回话的假跳
            if (cancelled || !shouldContinue()) break
            val elapsed = ((System.nanoTime() - start) / 1_000_000).toInt()
            val hop = parseTraceHop(ttl, output, elapsed)
            hops += hop
            onHop(hop)
            if (hop.reached) break
            silentStreak = if (hop.ip == null) silentStreak + 1 else 0
            if (silentStreak >= 5) break
        }
        return hops
    }

    /** 追完给一句人话：通没通、慢在哪一跳、断在哪。纯函数。 */
    fun traceVerdict(hops: List<TraceHop>): String {
        if (hops.isEmpty()) return "没追到"
        val responding = hops.filter { it.ip != null }
        if (responding.isEmpty()) return "一跳都没回话，可能没网或被拦"
        val end = hops.lastOrNull { it.reached }
        if (end == null) {
            return "追到第 ${responding.last().ttl} 跳就断了，后面没回话"
        }
        val first = hops.firstOrNull()
        if (first?.latencyMs != null && first.latencyMs > 30) {
            return "家里第一跳就 ${first.latencyMs}ms，先查 WiFi 和路由器"
        }
        var prev: Int? = null
        for (hop in hops) {
            val ms = hop.latencyMs ?: continue
            val before = prev
            if (before != null && ms - before > 80) {
                return "第 ${hop.ttl} 跳开始慢（${before}ms → ${ms}ms）"
            }
            prev = ms
        }
        val endMs = end.latencyMs
        return if (endMs != null && endMs > 80) {
            "通了，${end.ttl} 跳，但要 ${endMs}ms"
        } else {
            "通了，${end.ttl} 跳" + (endMs?.let { "，${it}ms" } ?: "")
        }
    }

    private fun tcpOpen(host: String, port: Int, timeoutMs: Int): Boolean {
        // 局域网扫描传的全是 IP 字面量，resolveForTcp 直接放行不查 DNS；
        // 万一传域名，解析也走有界通道，不在扫描线程里无界等
        val address = resolveForTcp(host, timeoutMs.toLong()) ?: return false
        return tcpOpen(address, port, timeoutMs)
    }

    private fun tcpOpen(address: InetAddress, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(address, port), timeoutMs) }
        true
    } catch (_: Exception) {
        false
    }
}
