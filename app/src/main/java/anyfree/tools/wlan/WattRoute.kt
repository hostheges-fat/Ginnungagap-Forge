package anyfree.tools.wlan

import anyfree.tools.core.normalizeHostName
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/** 一次选路结果：这个域名现在走哪个 IP，实测多快。 */
data class RouteResult(
    val host: String,
    val ip: String,
    val latencyMs: Int,
    val dnsServer: String,
    val checkedAtMs: Long
)

/**
 * Watt 式直连选路：同一域名向多家 DNS 问候选 IP，
 * 逐个 TCP 连 443 测速，选最快的缓存 10 分钟。
 * 本地通道命中缓存时直接用优选 IP 应答，不再等上游 DNS。
 * 只对直连名单域名生效；私网/保留地址一律不选，防 DNS 劫持回指内网。
 */
object WattRoute {
    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    /** 测失败后多久不再顺手重测：期间照常走上游 DNS，只是不优选。 */
    private const val FAILURE_BACKOFF_MS = 90 * 1000L

    /** 同时排队+在测的域名上限，再多顺手刷新直接丢弃，下次查询再说。 */
    private const val MAX_IN_FLIGHT = 24
    private const val DNS_TIMEOUT_MS = 1500
    private const val CONNECT_TIMEOUT_MS = 1200

    /** 候选 DNS：阿里、腾讯、114。只问 A 记录拿候选 IP。 */
    val dnsServers = listOf("223.5.5.5", "223.6.6.6", "119.29.29.29", "114.114.114.114")

    /** 界面上一键测速的代表域名，都是直连名单里的 HTTPS 站点。 */
    val probeTargets = listOf(
        "github.com", "api.github.com", "raw.githubusercontent.com",
        "objects.githubusercontent.com", "store.steampowered.com",
        "steamcommunity.com", "cdn.steamstatic.com"
    )

    /** 候选 IP 上限：再多也只是连一堆慢的，截断保速度。 */
    private const val MAX_CANDIDATES = 12

    // 直连名单是后缀匹配，子域名数量没有上限（CDN 一页几十个）。
    // 缓存和失败记录都必须有界，探测队列也一样，不然通道挂
    // 24 小时就是内存和耗电一起慢慢涨。见 BoundedRouteCache。
    private val cache = BoundedRouteCache(
        maxEntries = 128,
        ttlMs = CACHE_TTL_MS,
        failureBackoffMs = FAILURE_BACKOFF_MS,
        protectedHosts = probeTargets.toSet()
    )
    private val claims = ProbeClaims()
    // 问 DNS 的接收缓冲按探测线程复用，不每问一次分配 4KB
    private val udpBuffers = UdpReceiveBuffers(4096)
    private val inFlightClaim = Any()
    private val executor = Executors.newFixedThreadPool(4)

    // probe 内部并行问 DNS / 连 IP 用单独的池：probe 本身跑在 executor 上，
    // 再往同一个固定池塞子任务并阻塞等结果会把池占满死锁。
    private val probeExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "watt-probe").apply { isDaemon = true }
    }

    private val _results = MutableStateFlow<List<RouteResult>>(emptyList())
    val results: StateFlow<List<RouteResult>> = _results.asStateFlow()

    private val _probing = MutableStateFlow(false)
    val probing: StateFlow<Boolean> = _probing.asStateFlow()

    /**
     * 网络代次：切网就加一。上一张网还没测完的结果回来时
     * 代次对不上，直接丢弃，不能把旧网的优选 IP 写进新网缓存。
     */
    private val generation = AtomicLong(0)

    internal fun currentGeneration(): Long = generation.get()

    /** 切网：旧网测的优选 IP 全部作废；直连通道开着就在新网上重测。 */
    fun onNetworkChanged() {
        generation.incrementAndGet()
        cache.clear()
        _results.value = emptyList()
        val status = TunnelState.status.value
        if (status == EngineStatus.RUNNING || status == EngineStatus.STARTING) {
            probeAllAsync()
        }
    }

    /** 缓存里新鲜的优选 IP，没有或过期返回 null（过期顺手清掉）。 */
    fun cachedIp(host: String): String? =
        cache.get(normalizeHostName(host), System.currentTimeMillis())?.ip

    /**
     * 新鲜优选表（代表域名 -> IP），喂全开 sing-box hosts DNS。
     * 过期的一律不给：烘进配置的 IP 会一直应答到下次重载，
     * 拿旧答案冒充优选比不用更差。
     */
    fun freshPreferredHosts(): Map<String, String> =
        probeTargets.mapNotNull { host -> cachedIp(host)?.let { host to it } }
            .toMap()

    /** 优选 IP 还连不连得上 443（全开看门狗判过期用）。 */
    fun isReachable(ip: String): Boolean = tcpLatencyMs(ip, 443) != null

    /**
     * 后台刷新一个域名，不阻塞当前 DNS 查询。
     * 已有新鲜结果、刚测失败还在退避期、或探测队列已满时直接跳过：
     * 这是顺手优化，丢一次毫无损失，下次查询还会再来；
     * 不跳过的话，测不通的域名每次查询都重测一轮（4 家 DNS +
     * 最多 12 次 TCP 连接），一页几十个 CDN 子域名就是探测风暴。
     */
    fun refreshAsync(host: String) {
        val key = normalizeHostName(host)
        val startedGeneration = generation.get()
        val claimed = synchronized(inFlightClaim) {
            cache.shouldRefresh(key, System.currentTimeMillis(), claims.size(), MAX_IN_FLIGHT) &&
                claims.tryClaim(key, startedGeneration)
        }
        if (!claimed) return
        launchProbe(key, startedGeneration) {}
    }

    // 测速进行中再来的 onDone 不能丢：全开靠它把优选表补载进配置，
    // 丢了就得等下次开启才生效。排队等这一轮测完一起叫；
    // 这一轮中途切了网则整轮结果作废，回调顺延到新网重测完再叫，
    // 不拿旧网（或空）优选表去补载。probingGen 是在测那一轮的代次，
    // 与 doneCallbacks 同锁。
    private val doneCallbacks = mutableListOf<() -> Unit>()
    private var probingGen: Long? = null

    /** 界面一键测速：代表域名并行测，结果实时进 [results]。 */
    fun probeAllAsync(onDone: () -> Unit = {}) {
        val gen = generation.get()
        synchronized(doneCallbacks) {
            if (probingGen != null) {
                doneCallbacks += onDone
                return
            }
            probingGen = gen
            _probing.value = true
        }
        startProbeRound(gen, listOf(onDone))
    }

    private fun startProbeRound(gen: Long, callbacks: List<() -> Unit>) {
        val remaining = AtomicInteger(probeTargets.size)
        for (host in probeTargets) {
            launchOrWait(host, gen) {
                if (remaining.decrementAndGet() == 0) {
                    finishProbe(gen, callbacks)
                }
            }
        }
    }

    /**
     * 测一个代表域名并在测完（结果已发布/记账）后叫 [done]。
     * 已有同代次的顺手刷新在测就等它，不重复测、也不提前报完成——
     * 原先直接跳过，onDone 在结果发布前就跑了，全开补载漏掉这个
     * 域名。占着的是旧代次（切网前开始测的）就等它收尾后在新网
     * 重测：旧结果会被代次丢弃，跳过等于这个域名没人测，
     * 优选表缺它最长等看门狗 30 分钟。
     */
    private fun launchOrWait(host: String, gen: Long, done: () -> Unit) {
        val launch = claims.claimOrWait(host, gen) { stale ->
            if (stale) launchOrWait(host, generation.get(), done) else done()
        }
        if (launch) launchProbe(host, gen, done)
    }

    /** 真测一个域名：发布/记账都在释放占用之前，等待者醒来看到的是终局。 */
    private fun launchProbe(host: String, gen: Long, done: () -> Unit) {
        val submitted = runCatching {
            executor.execute {
                try {
                    // 显式测速不吃退避（用户/看门狗点了就要真测），
                    // 但失败照样记账，免得顺手刷新紧跟着又测一轮。
                    val result = probe(host)
                    if (result != null) {
                        publish(result, gen)
                    } else if (gen == generation.get()) {
                        cache.recordFailure(host, System.currentTimeMillis())
                    }
                } finally {
                    claims.finish(host)
                    done()
                }
            }
        }.isSuccess
        if (!submitted) {
            // 线程池拒了也不能把占用和等待者一起泄漏
            claims.finish(host)
            done()
        }
    }

    private fun finishProbe(finishedGen: Long, callbacks: List<() -> Unit>) {
        val queued: List<() -> Unit>
        val rerunGen: Long?
        synchronized(doneCallbacks) {
            queued = doneCallbacks.toList()
            doneCallbacks.clear()
            rerunGen = if (probeRoundRerun(finishedGen, generation.get())) {
                generation.get().also { probingGen = it }
            } else {
                probingGen = null
                _probing.value = false
                null
            }
        }
        if (rerunGen != null) {
            // 中途切了网：这一轮测的是旧网，回调顺延到新网这轮测完，
            // 补载拿到的是新网优选表。网络反复切就反复重测，
            // 每轮都有界且 probing 不放行新轮次，不会堆积。
            startProbeRound(rerunGen, callbacks + queued)
        } else {
            callbacks.forEach { it() }
            queued.forEach { it() }
        }
    }

    /** 测速期间切了网（代次变了）的结果不进缓存，那是上一张网的答案。 */
    internal fun publish(result: RouteResult, startedGeneration: Long) {
        if (startedGeneration != generation.get()) return
        val now = System.currentTimeMillis()
        cache.put(result, now)
        _results.value = cache.snapshot(now)
            .filter { it.host in probeTargets }
            .sortedBy { probeTargets.indexOf(it.host) }
    }

    /**
     * 同步测一个域名：多 DNS 并行收集候选 IP，再并行测 TCP 443 延迟取最快。
     * 串行时最坏 4×1.5s 问 DNS + 每个 IP 1.2s，一键测速要等几十秒；并行后
     * 上限约 1.5s + 1.2s。全失败返回 null，调用方照常走上游 DNS。
     */
    fun probe(host: String): RouteResult? {
        val answers = dnsServers.map { server ->
            probeExecutor.submit(Callable { server to queryA(server, host) })
        }.mapNotNull { runCatching { it.get() }.getOrNull() }
        val candidates = LinkedHashMap<String, String>() // ip -> 给出它的 DNS
        for ((server, ips) in answers) {
            for (ip in ips) {
                if (isPublicIpv4(ip) && ip !in candidates) candidates[ip] = server
            }
        }
        return pickFastest(host, candidates.entries.take(MAX_CANDIDATES).associate { it.key to it.value }) { ip ->
            tcpLatencyMs(ip, 443)
        }
    }

    /** 并行测每个候选 IP 的延迟，取最快；延迟相同按 IP 字典序，结果稳定可测。 */
    fun pickFastest(
        host: String,
        candidates: Map<String, String>,
        latencyMs: (String) -> Int?
    ): RouteResult? {
        if (candidates.isEmpty()) return null
        val measured = candidates.entries.map { (ip, server) ->
            probeExecutor.submit(Callable {
                latencyMs(ip)?.let { RouteResult(host, ip, it, server, System.currentTimeMillis()) }
            })
        }.mapNotNull { runCatching { it.get() }.getOrNull() }
        return measured.minWithOrNull(compareBy({ it.latencyMs }, { it.ip }))
    }

    private fun queryA(server: String, host: String): List<String> {
        return try {
            DatagramSocket().use { socket ->
                val payload = DnsPacket.buildQuery(host, 1, Random.nextInt(0, 65536))
                val address = InetAddress.getByName(server)
                // 连上上游后只收它的包；再校验事务 ID，串话的答案不进候选
                socket.connect(address, 53)
                socket.send(DatagramPacket(payload, payload.size, address, 53))
                val deadline = System.currentTimeMillis() + DNS_TIMEOUT_MS
                var answers: List<String> = emptyList()
                while (true) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    socket.soTimeout = remaining.toInt().coerceAtLeast(1)
                    val reply = udpBuffers.packet()
                    socket.receive(reply)
                    val candidate = reply.data.copyOf(reply.length)
                    if (DnsPacket.isResponseFor(payload, candidate)) {
                        answers = DnsPacket.parseAnswers(candidate)
                            .filter { it.contains('.') && !it.contains(':') }
                        break
                    }
                }
                answers
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun tcpLatencyMs(ip: String, port: Int): Int? {
        val started = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)
            }
            ((System.nanoTime() - started) / 1_000_000).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 只接受公网 IPv4。私网、环回、链路本地、组播、CGNAT、文档/基准测试
     * 保留段一律拒绝——DNS 被劫持时这些地址只会把流量引回内网或黑洞。
     * 前导零（010.0.0.1）也拒绝，避免下游按八进制误读。
     */
    fun isPublicIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            if (part.isEmpty() || part.any { !it.isDigit() }) return false
            if (part.length > 1 && part[0] == '0') return false
            part.toIntOrNull() ?: return false
        }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        val c = octets[2]
        return when {
            a == 0 || a == 10 || a == 127 -> false
            a == 100 && b in 64..127 -> false          // CGNAT 共享地址
            a == 172 && b in 16..31 -> false
            a == 192 && b == 168 -> false
            a == 169 && b == 254 -> false              // 链路本地
            a == 192 && b == 0 && c == 0 -> false      // IETF 特殊用途
            a == 192 && b == 0 && c == 2 -> false      // TEST-NET-1
            a == 198 && b == 51 && c == 100 -> false   // TEST-NET-2
            a == 203 && b == 0 && c == 113 -> false    // TEST-NET-3
            a == 198 && b in 18..19 -> false           // 基准测试
            a == 192 && b == 88 && c == 99 -> false    // 6to4 中继（已废弃）
            a >= 224 -> false                          // 组播 + 保留 + 广播
            else -> true
        }
    }
}

/**
 * 一轮测速要不要在新网重测：测的过程中切了网（代次变了）就要。
 * 旧轮结果会被代次丢弃，不重测的话代表域名优选表整轮缺失，
 * 只能等看门狗 30 分钟或下次开启。纯函数。
 */
internal fun probeRoundRerun(finishedGen: Long, currentGen: Long): Boolean =
    finishedGen != currentGen

/**
 * 域名探测占用表：同一域名同时只测一遍，占用记着开始时的网络代次。
 * 后来者可以登记等待：占用的代次与自己相同，测完叫它（结果已发布）；
 * 占用是旧代次（切网前开始、结果注定作废），测完叫它并标 stale，
 * 由它在新网重新占用重测。等待者在锁外叫，免得回调里再登记时死锁。
 */
internal class ProbeClaims {
    private class Claim(val generation: Long) {
        val waiters = mutableListOf<(stale: Boolean) -> Unit>()
    }

    private val claims = HashMap<String, Claim>()

    @Synchronized
    fun size(): Int = claims.size

    /** 没人测就占用并返回 true；已有人测返回 false（不登记等待）。 */
    @Synchronized
    fun tryClaim(host: String, generation: Long): Boolean {
        if (host in claims) return false
        claims[host] = Claim(generation)
        return true
    }

    /**
     * 没人测就占用并返回 true（调用方负责测完调 [finish]）；
     * 已有人测就登记 [onDone] 并返回 false。onDone 的 stale 表示
     * 占用的那遍是旧代次、结果作废，调用方需不需要重测自己定。
     */
    @Synchronized
    fun claimOrWait(
        host: String,
        generation: Long,
        onDone: (stale: Boolean) -> Unit
    ): Boolean {
        val existing = claims[host]
        if (existing == null) {
            claims[host] = Claim(generation)
            return true
        }
        val stale = existing.generation != generation
        existing.waiters += { onDone(stale) }
        return false
    }

    /** 测完释放占用并叫醒等待者；没占用时无副作用。 */
    fun finish(host: String) {
        val waiters = synchronized(this) {
            claims.remove(host)?.waiters?.toList().orEmpty()
        }
        waiters.forEach { it(false) }
    }
}

/**
 * 有界优选缓存 + 失败退避。原先两样都没有：直连后缀下的子域名
 * 来一个存一个、永不淘汰，测失败的域名每次查询都重测。
 * 通道 24 小时挂着，内存和探测耗电都只涨不落。
 *
 * 淘汰顺序：先清过期，再淘汰最久没被用到的；[protectedHosts]
 * （代表域名，喂全开优选表和界面）不被顺手测的子域名挤掉。
 * 失败记录同样有界，退避期过了自动失效。
 * 全部方法同步：条目上限 128，锁开销可以忽略，换来不用跟
 * 并发淘汰竞态较劲。
 */
internal class BoundedRouteCache(
    private val maxEntries: Int,
    private val ttlMs: Long,
    private val failureBackoffMs: Long,
    private val protectedHosts: Set<String> = emptySet()
) {
    // accessOrder=true：get 也算用过，淘汰的是真没人问的。
    private val entries = LinkedHashMap<String, RouteResult>(64, 0.75f, true)
    private val failures = LinkedHashMap<String, Long>()

    @Synchronized
    fun get(host: String, nowMs: Long): RouteResult? {
        val result = entries[host] ?: return null
        if (nowMs - result.checkedAtMs > ttlMs) {
            entries.remove(host)
            return null
        }
        return result
    }

    @Synchronized
    fun put(result: RouteResult, nowMs: Long) {
        failures.remove(result.host)
        if (nowMs - result.checkedAtMs > ttlMs) return
        entries[result.host] = result
        pruneExpired(nowMs)
        while (entries.size > maxEntries) {
            val victim = entries.keys.firstOrNull { it !in protectedHosts }
                ?: entries.keys.firstOrNull()
                ?: break
            entries.remove(victim)
        }
    }

    /** 新鲜的全部条目（过期顺手清掉），给界面结果列表用。 */
    @Synchronized
    fun snapshot(nowMs: Long): List<RouteResult> {
        pruneExpired(nowMs)
        return entries.values.toList()
    }

    /**
     * 顺手刷新值不值得测：已有新鲜结果不测，刚失败还在退避期
     * 不测，探测队列满了不测（丢弃无损失，下次查询再来）。
     */
    @Synchronized
    fun shouldRefresh(host: String, nowMs: Long, inFlightCount: Int, maxInFlight: Int): Boolean {
        if (inFlightCount >= maxInFlight) return false
        if (get(host, nowMs) != null) return false
        val failedAt = failures[host] ?: return true
        // 时钟回拨时 now 在失败时刻之前：不认这笔账，免得退避被拉长到离谱
        if (nowMs >= failedAt && nowMs - failedAt < failureBackoffMs) return false
        failures.remove(host)
        return true
    }

    @Synchronized
    fun recordFailure(host: String, nowMs: Long) {
        if (get(host, nowMs) != null) return
        failures.entries.removeAll { nowMs - it.value >= failureBackoffMs }
        failures.remove(host)
        failures[host] = nowMs
        while (failures.size > maxEntries) {
            failures.remove(failures.keys.first())
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        failures.clear()
    }

    private fun pruneExpired(nowMs: Long) {
        entries.entries.removeAll { nowMs - it.value.checkedAtMs > ttlMs }
    }
}

/**
 * 全开要不要为优选表重载：新鲜表非空且与已下发的不同才重载。
 * 重载会断现有连接，没变绝不重载；新鲜表为空（全测失败）
 * 也不重载，留着已下发的比退回普通解析更稳，
 * 真死了由看门狗单独处理。纯函数。
 */
fun preferredHostsChanged(
    applied: Map<String, String>,
    fresh: Map<String, String>
): Boolean = fresh.isNotEmpty() && fresh != applied
