package anyfree.tools.wlan

import android.content.Context
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 连接自检：出口 IP、IPv6、国内/国际延迟抖动丢包、DNS 解析。
 * 回答"现在到底通不通、慢在哪"，查不到就如实说查不到，不编数字。
 * 出口 IP 要问外部服务，用户点了自检才问。
 */
data class ProbeStats(
    val label: String,
    val avgMs: Int?,      // 全丢包时 null
    val jitterMs: Int?,   // 相邻样本差的平均，样本不足 null
    val lossPercent: Int
)

data class HealthReport(
    val exitIpv4: String?,
    val exitIpv6: String?,
    val domestic: ProbeStats,
    val international: ProbeStats,
    val dnsMs: Int?,
    val dnsSuspicious: Boolean, // github.com 解析到私网/保留地址，多半被污染
    /** 私人 DNS 严格模式的主机名；null 表示没开严格模式或读不到。 */
    val privateDnsServer: String? = null,
    val verdict: String
)

object HealthCheck {

    /** 一串 TCP 连接耗时算平均/抖动/丢包。null 样本算丢。纯函数。 */
    fun stats(label: String, samples: List<Int?>): ProbeStats {
        if (samples.isEmpty()) return ProbeStats(label, null, null, 100)
        val ok = samples.filterNotNull()
        val loss = ((samples.size - ok.size) * 100f / samples.size).roundToInt()
        if (ok.isEmpty()) return ProbeStats(label, null, null, loss)
        val avg = ok.average().roundToInt()
        val jitter = if (ok.size < 2) null else
            ok.zipWithNext { a, b -> abs(a - b) }.average().roundToInt()
        return ProbeStats(label, avg, jitter, loss)
    }

    /** 从出口查询服务的返回文本里抠 IP。纯函数，抠不到返回 null。 */
    fun extractIp(text: String, ipv6: Boolean): String? {
        if (ipv6) {
            val match = Regex("""[0-9a-fA-F]{0,4}(?::[0-9a-fA-F]{0,4}){2,7}""")
                .findAll(text)
                .map { it.value.trim(':') }
                .firstOrNull { it.contains(':') && it.length >= 4 }
            return match
        }
        return Regex("""\d{1,3}(?:\.\d{1,3}){3}""").findAll(text)
            .map { it.value }
            .firstOrNull { NetTools.isValidIpv4(it) }
    }

    /**
     * github.com 的解析结果可不可疑。纯函数。
     * 原先只认公网 IPv4：双栈/纯 IPv6 网络只回 AAAA（或 NAT64 合成
     * 地址）时，正常解析也被判污染，结论直接误报「DNS 解析异常」。
     * 现在按地址族判：任一公网地址（v4/v6/NAT64 内嵌公网 v4）即正常；
     * 全是私网/保留/认不出才可疑。空列表是没解析到，不算污染。
     */
    fun dnsSuspicious(addresses: List<String>): Boolean =
        addresses.isNotEmpty() && addresses.none { isPublicAddress(it) }

    internal fun isPublicAddress(address: String): Boolean {
        val value = address.trim()
        if (':' !in value) return WattRoute.isPublicIpv4(value)
        if (DnsUpstream.isPublicIpv6(value)) return true
        // NAT64 64:ff9b::/96 合成地址：内嵌的公网 IPv4 决定真假。
        // 只对字面量解析（字符集先挡住主机名，不触发 DNS 查询）。
        if (!value.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return false
        }
        val bytes = runCatching {
            java.net.InetAddress.getByName(value).address
        }.getOrNull() ?: return false
        if (bytes.size != 16) return false
        val nat64Prefix = byteArrayOf(0x00, 0x64, 0xff.toByte(), 0x9b.toByte())
        if (!bytes.copyOfRange(0, 4).contentEquals(nat64Prefix)) return false
        if (bytes.copyOfRange(4, 12).any { it != 0.toByte() }) return false
        val embedded = bytes.copyOfRange(12, 16)
            .joinToString(".") { (it.toInt() and 0xFF).toString() }
        return WattRoute.isPublicIpv4(embedded)
    }

    /** 出口查询还剩多少超时可用；到点返回 0，调用方别再试下一家。纯函数。 */
    internal fun remainingTimeoutMs(deadlineMs: Long, nowMs: Long, capMs: Int): Int =
        (deadlineMs - nowMs).coerceIn(0L, capMs.toLong()).toInt()

    /**
     * 等一路结果到共用截止时刻为止，过期返回 null 并取消这一路。
     * 原先五路逐个各等 7 秒：并行跑的任务只要有两路挂住
     * （系统解析器无超时、出口服务滴水慢发），界面「检测中」
     * 就从注释里写的最坏约 6 秒拖成十几二十秒。已完成的
     * 结果哪怕过了截止时刻也照常拿，不白扔。
     */
    internal fun <T> awaitUntil(
        future: Future<T>,
        deadlineNanos: Long,
        nanoTime: () -> Long = System::nanoTime
    ): T? {
        val remaining = deadlineNanos - nanoTime()
        if (remaining <= 0) {
            if (!future.isDone) future.cancel(true)
            return if (future.isDone && !future.isCancelled) {
                runCatching { future.get() }.getOrNull()
            } else {
                null
            }
        }
        return try {
            future.get(remaining, TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: InterruptedException) {
            // 中断标记被 get 吃掉要还回去：不还的话调用方逐路
            // 收集时每一路都会重新等满剩余预算，取消等于没取消
            future.cancel(true)
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        }
    }

    /** 一句结论。纯函数。 */
    fun verdict(
        exitIpv4: String?,
        domestic: ProbeStats,
        international: ProbeStats,
        dnsSuspicious: Boolean,
        privateDnsStrict: Boolean = false,
        exitIpv6: String? = null
    ): String = when {
        domestic.avgMs == null && international.avgMs == null ->
            "国内国际都不通，先看 WiFi 和路由器"
        dnsSuspicious ->
            "DNS 解析异常，点一键优化"
        // 严格模式下解析绕过通道，拦截会漏；连不上时更是全站打不开。
        // 排在国际不通前面：它可能正是国际打不开的原因。
        privateDnsStrict ->
            "私人 DNS 开着，拦截会漏，改成自动"
        domestic.avgMs != null && international.avgMs == null ->
            "国内通、国际不通，点一键优化"
        // 纯 IPv6 网络没有 v4 出口不算查不到，v6 出口查到就是查到
        exitIpv4 == null && exitIpv6 == null ->
            "能连通，但出口查不到"
        (domestic.lossPercent >= 40 || international.lossPercent >= 40) ->
            "丢包多，不稳，先查信号和信道"
        (domestic.jitterMs ?: 0) > 30 || (international.jitterMs ?: 0) > 50 ->
            "延迟跳得厉害，游戏视频会卡"
        (international.avgMs ?: 0) > 250 ->
            "国际慢，换个 VPN 节点"
        else -> "正常"
    }

    /** 全套自检，阻塞调用，放 IO 线程。各路并行，共用截止时刻最坏 7 秒。 */
    fun run(context: Context? = null): HealthReport {
        // 严格模式才记主机名（可能为空串，读不到名字但确定开着）
        val privateDnsServer = (context?.let { PrivateDns.read(it) }
            as? PrivateDnsState.Strict)?.server
        val pool = Executors.newFixedThreadPool(6) { r ->
            Thread(r, "health-check").apply { isDaemon = true }
        }
        try {
            val exit4 = pool.submit(Callable { fetchExitIp(ipv6 = false) })
            val exit6 = pool.submit(Callable { fetchExitIp(ipv6 = true) })
            val domestic = pool.submit(Callable {
                stats("国内", probeSeries("223.5.5.5", 53))
            })
            val international = pool.submit(Callable {
                stats("国际", probeSeries("1.1.1.1", 443))
            })
            val dns = pool.submit(Callable { NetTools.lookup("github.com") })

            // 五路共用一个截止时刻：各等各的 7 秒会叠成几十秒（见 awaitUntil）
            val deadlineNanos = System.nanoTime() + 7_000_000_000L
            val ip4 = awaitUntil(exit4, deadlineNanos)
            val ip6 = awaitUntil(exit6, deadlineNanos)
            val dom = awaitUntil(domestic, deadlineNanos)
                ?: ProbeStats("国内", null, null, 100)
            val intl = awaitUntil(international, deadlineNanos)
                ?: ProbeStats("国际", null, null, 100)
            val lookup = awaitUntil(dns, deadlineNanos)
            // github.com 全解析到私网/保留地址 = 污染或劫持的典型样子
            val suspicious = lookup != null && dnsSuspicious(lookup.addresses)
            return HealthReport(
                exitIpv4 = ip4,
                exitIpv6 = ip6,
                domestic = dom,
                international = intl,
                dnsMs = lookup?.latencyMs,
                dnsSuspicious = suspicious,
                privateDnsServer = privateDnsServer,
                verdict = verdict(
                    ip4, dom, intl, suspicious,
                    privateDnsStrict = privateDnsServer != null,
                    exitIpv6 = ip6
                )
            )
        } finally {
            pool.shutdownNow()
        }
    }

    private fun probeSeries(host: String, port: Int, times: Int = 5): List<Int?> =
        (1..times).map {
            val start = System.nanoTime()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 1200)
                }
                ((System.nanoTime() - start) / 1_000_000).toInt()
            } catch (_: Exception) {
                null
            }
        }

    private fun fetchExitIp(ipv6: Boolean): String? {
        // 整路封顶：run() 只等 7 秒，原先三家各等满 2.5+2.5 秒能拖 15 秒，
        // 超时后线程还挂着连下一家，反复自检越积越多。剩多少时间用多少，
        // 到点不再试下一家，线程自己收尾。
        val deadlineMs = System.currentTimeMillis() + 6_500
        val deadlineNanos = System.nanoTime() + 6_500_000_000L
        // 多个来源轮试：直连时国际服务可能不通，国内服务兜底
        val urls = if (ipv6) listOf(
            "https://api6.ipify.org",
            "https://ipv6.icanhazip.com"
        ) else listOf(
            "https://api.ipify.org",
            "https://ip.3322.net",
            "https://myip.ipip.net"
        )
        for (url in urls) {
            val timeoutMs = remainingTimeoutMs(
                deadlineMs, System.currentTimeMillis(), 2500
            )
            if (timeoutMs <= 0) break
            var conn: HttpURLConnection? = null
            // 单次读超时挡不住滴水慢发（每几秒给一字节，读超时永不触发，
            // 响应头阶段同理）：到整路截止时刻就断连接把线程顶出来，
            // 不然 run() 虽已按截止时刻收尾，这条线程还挂着、反复自检越积越多。
            // 看门狗按整路剩余预算走，不按单步上限，慢但真通的源不误杀
            val budgetMs = remainingTimeoutMs(
                deadlineMs, System.currentTimeMillis(), 6_500
            )
            val cancelWatchdog = SpeedTest.startStopWatchdog(
                { true }, budgetMs.toLong()
            ) { conn?.disconnect() }
            val text = try {
                runCatching {
                    val c = URL(url).openConnection() as HttpURLConnection
                    conn = c
                    c.connectTimeout = timeoutMs
                    c.readTimeout = timeoutMs
                    c.setRequestProperty("User-Agent", "AnyFREE-WLAN")
                    try {
                        if (c.responseCode != 200) null
                        // 出口 IP 就一行，封顶读+总时限：对端异常回大内容不吃内存，
                        // 滴水慢发过了整路截止时刻整份放弃
                        else c.inputStream.use {
                            readBytesCapped(it, 4096, deadlineNanos)
                                ?.toString(Charsets.UTF_8)
                        }
                    } finally {
                        c.disconnect()
                    }
                }.getOrNull()
            } finally {
                cancelWatchdog()
            } ?: continue
            extractIp(text, ipv6)?.let { return it }
        }
        return null
    }
}
