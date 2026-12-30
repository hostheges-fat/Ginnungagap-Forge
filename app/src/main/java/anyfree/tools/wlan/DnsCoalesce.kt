package anyfree.tools.wlan

import anyfree.tools.core.normalizeHostName
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * 直连通道的重复查询合并：同一域名同一类型同时被问很多遍
 * （应用冷启动、系统解析器重试、一页几十个组件一起解析），
 * 原先每条都单独向上游发一轮（每家发两次、还带备用），
 * 上游慢时 24 个处理线程全堵在同一条查询的副本上，
 * 真正不同的查询排队排到被丢，户外还白发一堆包。
 *
 * 现在第一条当领队真去问，后来的同键查询等领队的答案，
 * 拿到后把事务 ID 和问题段换成自己的再回（大小写原样，
 * 解析器可能按大小写校验）。领队失败（上游全灭）也共享：
 * 领队已经每家发两次带备用问过了，副本再各问一轮只是
 * 在上游故障时放大流量，系统解析器会自己重试整条查询。
 *
 * 只合并形态最普通的查询（与 DnsCache 同一口径：无 EDNS、
 * 无 CD 位、单问题 IN 类），键带上游链、RD/AD 位：
 * 要的答案口径不一样的查询绝不共享。拦截/用户规则在合并
 * 之前判（LocalVpnService 的顺序），改规则立刻生效；
 * cloaking 链检查每条各自做，不共享判定结果。
 * 在途表有界：满了新查询不合并、自己去问，不排队等。
 * 切网清空（NetworkWatch）：新网的查询不搭旧网领队的车，
 * 已在等的副本照常拿旧答案（它们本就是旧网发的）。
 * 纯逻辑无安卓依赖，可单测。
 */
class DnsInFlight(private val maxEntries: Int = 256) {

    data class Key(
        val chain: String,
        val host: String,
        val qtype: Int,
        val flags: Int
    )

    /** 领队的结果：应答字节 + 实际应答的上游；null 是上游全灭。 */
    class Shared(val result: Pair<ByteArray, String>?)

    inner class Ticket internal constructor(
        private val key: Key,
        val isLeader: Boolean,
        private val future: CompletableFuture<Shared>
    ) {
        /** 领队问完了叫醒所有副本。重复调用只有第一次算数。 */
        fun complete(result: Pair<ByteArray, String>?) {
            synchronized(this@DnsInFlight) {
                // 只摘自己这一票：切网清空后同键可能已有新领队，
                // 旧领队收尾不能把新票摘掉
                if (inFlight[key] === future) inFlight.remove(key)
            }
            future.complete(Shared(result))
        }

        /**
         * 副本等领队答案。等满 [timeoutMs] 还没回来返回 null，
         * 调用方自己去问——领队卡死不能把副本一起拖死。
         * 领队明确失败返回 Shared(null)，与超时分得开。
         */
        fun await(timeoutMs: Long): Shared? =
            runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
                .getOrNull()
    }

    private val inFlight = HashMap<Key, CompletableFuture<Shared>>()

    /**
     * 领一张票：同键已有领队就是副本；没有就自己当领队。
     * 在途表满且同键没人问返回 null，调用方不合并自己问。
     */
    @Synchronized
    fun acquire(key: Key): Ticket? {
        inFlight[key]?.let { return Ticket(key, isLeader = false, it) }
        if (inFlight.size >= maxEntries) return null
        val future = CompletableFuture<Shared>()
        inFlight[key] = future
        return Ticket(key, isLeader = true, future)
    }

    /** 切网：新查询不再搭旧网领队的车。已领的票不受影响。 */
    @Synchronized
    fun clear() {
        inFlight.clear()
    }

}

internal class DnsNetwork {
    val cache = DnsCache()
    val inFlight = DnsInFlight()
    val upstream = DomesticDnsRoute()

    companion object {
        @Volatile var current = DnsNetwork()
            private set

        fun onNetworkChanged() {
            current = DnsNetwork()
        }
    }
}

/**
 * 这条查询能不能合并、键是什么。形态不普通（EDNS/CD 等，
 * 与 DnsCache 同口径）返回 null，照常单独转发。
 * RD/AD 位进键：递归/校验口径不同的查询答案可能不同。
 */
fun dnsInFlightKey(
    queryDns: ByteArray,
    host: String,
    qtype: Int,
    chain: List<String>
): DnsInFlight.Key? {
    val flags = DnsCache.queryFlags(queryDns) ?: return null
    return DnsInFlight.Key(
        chain = chain.joinToString(","),
        host = normalizeHostName(host),
        qtype = qtype,
        flags = flags
    )
}

/**
 * 把领队的应答改成副本自己的：事务 ID 和问题段换副本的
 * （域名大小写原样回），其余原样。改不动返回 null，
 * 调用方自己去问，不回一份对不上的答案。
 */
fun adaptDnsResponse(queryDns: ByteArray, response: ByteArray): ByteArray? {
    if (response.size < 12) return null
    val queryEnd = dnsQuestionEnd(queryDns) ?: return null
    val responseEnd = dnsQuestionEnd(response) ?: return null
    val out = ByteArray(queryEnd + (response.size - responseEnd))
    System.arraycopy(response, 0, out, 0, 12)
    out[0] = queryDns[0]
    out[1] = queryDns[1]
    System.arraycopy(queryDns, 12, out, 12, queryEnd - 12)
    System.arraycopy(response, responseEnd, out, queryEnd, response.size - responseEnd)
    return out
}

/** 问题段结束偏移（域名+QTYPE+QCLASS），解析不动返回 null。 */
internal fun dnsQuestionEnd(dns: ByteArray): Int? {
    var pos = 12
    while (pos < dns.size) {
        val len = dns[pos].toInt() and 0xFF
        if (len == 0) {
            pos++
            break
        }
        if (len and 0xC0 != 0) return null
        pos += 1 + len
    }
    if (pos + 4 > dns.size) return null
    return pos + 4
}
