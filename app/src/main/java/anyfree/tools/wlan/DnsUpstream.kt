package anyfree.tools.wlan

import java.io.InputStream
import java.net.DatagramPacket

internal class DomesticDnsRoute(private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private var primary: String? = null
    private var firstMiss: Long? = null
    private var preferBackupUntil = 0L
    private var revision = 0L
    private val samples = LongArray(4)
    private val measured = LongArray(4)
    private var nextSample = 0
    private var sampleCount = 0

    fun resolve(
        servers: List<String>, lan: Boolean,
        udp: (String, Int, Int) -> ByteArray?, tcp: (String) -> ByteArray?
    ): Pair<ByteArray, String>? {
        if (lan || servers.size != 2 || servers.any { it !in DnsUpstream.domestic }) {
            return DnsUpstream.resolve(servers, lan, { server, sends -> udp(server, sends, DnsUpstream.WAIT_MS) }, tcp)
        }
        val backupFirst: Boolean
        val ticket: Long
        val firstWait: Int
        synchronized(this) {
            val now = nowMs()
            if (primary != servers.first() || preferBackupUntil in 1..now) {
                primary = servers.first()
                reset()
            }
            backupFirst = preferBackupUntil > now
            ticket = revision
            firstWait = if (sampleCount == samples.size && now - measured[nextSample] in 0 until 60_000L) {
                (samples.max() * 4L).coerceIn(250L, DnsUpstream.WAIT_MS.toLong()).toInt()
            } else DnsUpstream.WAIT_MS
        }
        val order = if (backupFirst) servers.asReversed() else servers
        var firstTimedOut = false
        var firstAttempt = true
        var responseTime: Long? = null
        val result = DnsUpstream.resolve(order, false, { server, sends ->
            if (!firstAttempt) udp(server, sends, DnsUpstream.WAIT_MS) else {
                firstAttempt = false
                val started = nowMs()
                udp(server, sends, firstWait).also { answer ->
                    firstTimedOut = answer == null
                    if (answer != null && !DnsUpstream.isServerFailure(answer) && !DnsPacket.isTruncated(answer)) {
                        responseTime = nowMs() - started
                    }
                }
            }
        }, tcp)
        synchronized(this) {
            if (ticket != revision) return result
            val elapsed = responseTime
            if (elapsed != null && elapsed in 0..DnsUpstream.WAIT_MS.toLong()) {
                samples[nextSample] = elapsed
                measured[nextSample] = nowMs()
                nextSample = (nextSample + 1) % samples.size
                sampleCount = (sampleCount + 1).coerceAtMost(samples.size)
            } else sampleCount = 0
            val answered = result?.takeUnless { DnsUpstream.isServerFailure(it.first) }?.second
            when {
                backupFirst -> if (answered != order.first()) reset()
                !firstTimedOut || answered != order.last() -> if (firstMiss != null) reset()
                else -> {
                    val now = nowMs()
                    val previous = firstMiss
                    if (previous != null && now - previous in 0..15_000L) {
                        reset()
                        preferBackupUntil = now + 60_000L
                    } else firstMiss = now
                }
            }
        }
        return result
    }

    private fun reset() {
        revision++
        sampleCount = 0
        firstMiss = null
        preferBackupUntil = 0L
    }
}

/**
 * 直连通道的上游选择纯逻辑：问谁、失败了换谁、借来的 DNS 能不能用。
 *
 * 两条规矩：
 * 1. 借 WireGuard 配置的 DNS 只借公网地址。Proton 等配置里写的多是
 *    隧道内私网地址（10.2.0.1 一类），直连模式没有隧道，往那儿问
 *    每条查询都等到超时，等于 DNS 全灭。
 * 2. 备用上游只在国内公共 DNS 之间互备。主上游是配置里指定的
 *    公网 DNS 时不擅自换国内的：答案口径和查询去向都变了，
 *    宁可如实失败让系统重试。
 */
object DnsUpstream {

    /** 国内公共 DNS，互为备用（与 Watt 选路问的几家一致）。 */
    val domestic = listOf("223.5.5.5", "119.29.29.29", "223.6.6.6", "114.114.114.114")

    /** 每家上游发几次：UDP 丢包在 WiFi 上常见，只发一次丢了就干等。 */
    const val SENDS_PER_UPSTREAM = 2

    /** 每次发送等多久。两家各两次的最坏总时长与旧的一次等 3 秒相当。 */
    const val WAIT_MS = 800

    /** 实际要问的上游顺序：主上游在前，国内的再带一家备用。 */
    fun chain(primary: String): List<String> {
        val first = primary.trim()
        if (first.isEmpty()) return listOf(domestic.first())
        if (first !in domestic) return listOf(first)
        val backup = domestic.first { it != first }
        return listOf(first, backup)
    }

    internal fun resolve(
        servers: List<String>,
        lan: Boolean,
        udp: (String, Int) -> ByteArray?,
        tcp: (String) -> ByteArray?
    ): Pair<ByteArray, String>? {
        val fastBackup = !lan && servers.size == 2 && servers.all { it in domestic }
        var retryPrimary = false
        var failure: Pair<ByteArray, String>? = null
        fun ask(server: String, sends: Int, primary: Boolean = false): Pair<ByteArray, String>? {
            val datagram = udp(server, sends)
            if (datagram == null) {
                if (primary) retryPrimary = true
                return null
            }
            val answer = if (DnsPacket.isTruncated(datagram)) tcp(server) ?: return null else datagram
            if (!isServerFailure(answer)) return answer to server
            failure = answer to server
            return null
        }
        for ((index, server) in servers.withIndex()) {
            val first = fastBackup && index == 0
            ask(server, if (first) 1 else SENDS_PER_UPSTREAM, first)?.let { return it }
        }
        if (retryPrimary) ask(servers.first(), SENDS_PER_UPSTREAM - 1)?.let { return it }
        return failure
    }

    /**
     * 配置里借来的 DNS 在直连模式能不能问：公网 IPv4 或公网 IPv6 才行。
     * 私网/保留地址是隧道内或局域网里的，直连问过去只会超时或问错人。
     */
    fun usableBorrowed(dns: String): Boolean {
        val value = dns.trim()
        if (value.isEmpty()) return false
        if (':' in value) return isPublicIpv6(value)
        return WattRoute.isPublicIpv4(value)
    }

    /**
     * 公网 IPv6 判定：先真解析，再只认全球单播 2000::/3。
     *
     * 原先只看字符串前缀（fe8/fc/fd 开头拒、其余放行），展开写法
     * 的回环 0:0:0:0:0:0:0:1、v4 映射私网 ::ffff:10.0.0.1、多播
     * ff02::1、文档段 2001:db8::1 全都放行，连 a:b 这种根本不是
     * 地址的写法也放行。借到这种上游后每条非直连查询都先撞上它、
     * 失败也不回退默认上游（chain 对非国内上游不带备用），等于
     * 直连模式 DNS 全灭。解析不了或不在全球单播里一律不借，
     * 调用方自然落回默认上游。
     */
    internal fun isPublicIpv6(value: String): Boolean {
        // 区域标识（fe80::1%wlan0）、方括号、内嵌空白都不是配置里
        // 能直接问的 DNS 地址
        if (value.length > 45 || value.any { it == '%' || it == '[' || it == ']' || it.isWhitespace() }) {
            return false
        }
        var text = value
        if ('.' in text) {
            // 末尾嵌 IPv4（::ffff:1.2.3.4 一类）：嵌的必须是公网
            // IPv4，再换算成两组十六进制统一解析
            val cut = text.lastIndexOf(':')
            if (cut < 0) return false
            val tail = text.substring(cut + 1)
            if (!WattRoute.isPublicIpv4(tail)) return false
            val octets = tail.split('.').map { it.toInt() }
            text = text.substring(0, cut + 1) +
                (octets[0] * 256 + octets[1]).toString(16) + ":" +
                (octets[2] * 256 + octets[3]).toString(16)
        }
        val groups = parseIpv6Groups(text) ?: return false
        // 全球单播 2000::/3 之外（回环/链路本地/唯一本地/多播/
        // v4 映射/未指定……）都不是能直连问的公网 DNS
        if (groups[0] !in 0x2000..0x3FFF) return false
        return when {
            groups[0] == 0x2001 && groups[1] == 0x0DB8 -> false // 文档段
            groups[0] == 0x3FFF && groups[1] and 0xF000 == 0 -> false // 文档段 3fff::/20
            groups[0] == 0x2001 && groups[1] == 0x0000 -> false // Teredo 隧道地址
            groups[0] == 0x2001 && groups[1] == 0x0002 && groups[2] == 0 -> false // 基准测试
            groups[0] == 0x2001 && groups[1] and 0xFFF0 == 0x0020 -> false // ORCHIDv2
            groups[0] == 0x2002 -> false // 6to4 中继地址
            else -> true
        }
    }

    /** IPv6 文本拆成 8 组数值；写法不合法返回 null。 */
    private fun parseIpv6Groups(text: String): IntArray? {
        if (":::" in text) return null
        val halves = text.split("::")
        if (halves.size > 2) return null
        fun side(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val pieces = part.split(':')
            val values = ArrayList<Int>(pieces.size)
            for (piece in pieces) {
                if (piece.isEmpty() || piece.length > 4 ||
                    piece.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }
                ) {
                    return null
                }
                values += piece.toInt(16)
            }
            return values
        }
        val left = side(halves[0]) ?: return null
        if (halves.size == 1) {
            return if (left.size == 8) left.toIntArray() else null
        }
        val right = side(halves[1]) ?: return null
        // :: 至少代表一组全零，明写超过 7 组就是写错了
        if (left.size + right.size > 7) return null
        val groups = IntArray(8)
        left.forEachIndexed { index, group -> groups[index] = group }
        right.forEachIndexed { index, group ->
            groups[8 - right.size + index] = group
        }
        return groups
    }

    /**
     * TCP 重问整次预算：连接+读长度+读正文共用一个截止时刻。
     * 两家上游各来一遍加 UDP 轮次，最坏仍在合并查询领队等
     * 15 秒之内，副本不用自己再问一遍放大流量。
     */
    const val TCP_BUDGET_MS = 5000L

    /** 单次读最多等多久，预算剩余更少时按剩余来。 */
    const val TCP_READ_CAP_MS = 3000

    /**
     * 从 TCP 流读满 [count] 字节，整段不许拖过 [deadlineNanos]。
     *
     * 原先只有单次读超时：上游滴水慢发（每 2.9 秒给一字节）
     * 时读超时永不触发，一条 64KB 应答能把工作线程占到天荒
     * 地老，24 个处理线程几个这样的就全堵死。现在每次读前
     * 把读超时压到预算剩余，堵住的读到点自己醒；预算耗光
     * 或对方提前断开返回 null，调用方换下一家或如实失败。
     * 读满正好压线不算超时，数据已经到手就用。
     */
    internal fun readExactBefore(
        input: InputStream,
        count: Int,
        deadlineNanos: Long,
        setReadTimeoutMs: (Int) -> Unit,
        nanoTime: () -> Long = System::nanoTime
    ): ByteArray? {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val remainingMs = RuleSetUpdate.stepTimeoutMs(
                deadlineNanos, nanoTime(), TCP_READ_CAP_MS
            )
            if (remainingMs <= 0) return null
            setReadTimeoutMs(remainingMs)
            val read = input.read(buf, offset, count - offset)
            if (read < 0) return null
            offset += read
        }
        return buf
    }

    /** 应答的 RCODE，报文太短返回 -1。 */
    fun rcode(response: ByteArray): Int =
        if (response.size < 4) -1 else response[3].toInt() and 0x0F

    /**
     * 这家上游自己出问题了（SERVFAIL/REFUSED），值得换一家再问。
     * NXDOMAIN 是正常答案，不换；换了只会多等一轮还可能问出别的口径。
     */
    fun isServerFailure(response: ByteArray): Boolean =
        rcode(response) == 2 || rcode(response) == 5
}

/**
 * 非直连查询的上游选择缓存（主上游 + 备用链）。
 *
 * 原先每条非直连查询都重算一遍：扫配置列表挑默认节点、读已选
 * 偏好、把配置的 DNS 字符串切分、逐个判借用资格，再拼备用链。
 * 结果只取决于三样东西——配置集合/已选（[generation] 代次，
 * 导入/删除/换节点时递增）、不用 VPN 开关、上游设置——三样
 * 没变就直接用上次的；任一样变了下一条查询重算，改完立刻
 * 生效的语义不变。计算持锁，冷启动几十条查询一起到也只算一遍。
 */
internal class UpstreamChoiceCache {
    private class Entry(
        val generation: Long,
        val vpnDisabled: Boolean,
        val upstreamDns: String,
        val choice: Pair<String, List<String>>
    ) {
        fun matches(generation: Long, vpnDisabled: Boolean, upstreamDns: String) =
            this.generation == generation &&
                this.vpnDisabled == vpnDisabled &&
                this.upstreamDns == upstreamDns
    }

    @Volatile private var entry: Entry? = null

    fun get(
        generation: Long,
        vpnDisabled: Boolean,
        upstreamDns: String,
        computePrimary: () -> String
    ): Pair<String, List<String>> {
        entry?.takeIf { it.matches(generation, vpnDisabled, upstreamDns) }
            ?.let { return it.choice }
        return synchronized(this) {
            entry?.takeIf { it.matches(generation, vpnDisabled, upstreamDns) }
                ?.choice
                ?: run {
                    val primary = computePrimary()
                    (primary to DnsUpstream.chain(primary)).also { choice ->
                        entry = Entry(generation, vpnDisabled, upstreamDns, choice)
                    }
                }
        }
    }
}

/**
 * UDP 应答接收缓冲，按线程复用。
 *
 * 原先每条没命中缓存的查询向上游问一次就新分配一份 16KB 缓冲
 * （串话包/重发还要再分配），24 小时挂着纯属白耗：分配加清零
 * 的账每条查询都付，应答本身通常只有几百字节。现在每个处理
 * 线程留一份反复用，线程池空闲 60 秒回收线程时缓冲随之释放，
 * 不常驻。应答交出去前仍 copyOf 成独立字节数组（缓存/合并
 * 共享都靠它），复用的只是接收暂存，不会被下一条查询改写。
 *
 * 复用 DatagramPacket 的坑：receive 后 length 变成实际收到的
 * 长度，不重置下一次 receive 就只能收这么多、大应答被静默
 * 截断。packet() 每次都把 length 恢复满格。
 */
internal class UdpReceiveBuffers(private val size: Int) {
    private val local = ThreadLocal<DatagramPacket>()

    fun packet(): DatagramPacket {
        val packet = local.get() ?: DatagramPacket(ByteArray(size), size)
            .also { local.set(it) }
        packet.length = size
        return packet
    }
}
