package anyfree.tools.wlan

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 节点测速选最快：导入了多份配置（Proton 免费节点一堆）时，
 * 并行 ping 各服务器，延迟最低的自动选上，不用一份份手试。
 *
 * 测的是到服务器的往返延迟，不是吞吐；日本和美国节点差几百毫秒，
 * 这一项就够分胜负。ping 不通退 TCP 连通估（NetTools.pingMs），
 * 都不通记超时、如实显示，绝不因为测不通就乱换节点。
 *
 * 本 app 的流量不进自己的通道，所以全开运行中测到的也是直连路径的延迟。
 */

/** 从 endpoint 里取出主机：host:port、[ipv6]:port、裸 host。取不出返回 null。 */
fun endpointHost(endpoint: String): String? {
    val s = endpoint.trim()
    if (s.isEmpty() || s.any { it.isWhitespace() }) return null
    if (s.startsWith("[")) {
        val close = s.indexOf(']')
        if (close <= 1) return null
        val rest = s.substring(close + 1)
        if (rest.isNotEmpty() &&
            !(rest.startsWith(":") && rest.substring(1).toIntOrNull() in 1..65535)
        ) {
            return null
        }
        return s.substring(1, close)
    }
    val colon = s.lastIndexOf(':')
    if (colon < 0) return s
    // 多个冒号又没括号是裸 IPv6，没有端口概念，整串就是主机
    if (s.indexOf(':') != colon) return s
    val host = s.substring(0, colon)
    val port = s.substring(colon + 1).toIntOrNull()
    if (host.isEmpty() || port !in 1..65535) return null
    return host
}

/** endpoint 里可测速的主机：域名/IPv4/IPv6 字面量，非法或选项注入一律 null。 */
fun nodeProbeHost(endpoint: String): String? {
    val host = endpointHost(endpoint) ?: return null
    return host.takeIf {
        NetTools.isValidDomain(it) || NetTools.isValidIpv4(it) || NetTools.isValidIpv6(it)
    }
}

/** 参选节点：有 WireGuard 就只比 WireGuard（正妻优先），没有才比 OpenVPN。 */
fun nodeCandidates(configs: List<VpnConfig>): List<VpnConfig> {
    val wg = configs.filter { it.protocol == VpnProtocol.WIREGUARD }
    return wg.ifEmpty { configs }
}

/**
 * 按测速结果挑赢家：延迟最低的；并列时保住当前已选，不无谓切换。
 * 全超时返回 null，调用方不换节点。
 */
fun pickFastestNode(
    configs: List<VpnConfig>,
    latencies: Map<String, Int?>,
    currentFileName: String?
): VpnConfig? = nodeCandidates(configs)
    .mapNotNull { config -> latencies[config.fileName]?.let { config to it } }
    .minWithOrNull(
        compareBy<Pair<VpnConfig, Int>> { it.second }
            .thenBy { if (it.first.fileName == currentFileName) 0 else 1 }
    )
    ?.first

/** 配置行右侧文案：没测过只显示原样，测过带延迟，测不通如实写超时。 */
fun nodeLatencyLabel(base: String, measured: Boolean, latencyMs: Int?): String = when {
    !measured -> base
    latencyMs == null -> "$base · 超时"
    else -> "$base · ${latencyMs}ms"
}

/**
 * 测速分波计划：并行度、每波截止、波数。纯函数。
 * 原先固定 8 线程 + 整批 5 秒：内置 26 个节点时排在后面的
 * 根本没轮到测，就被记成「超时」，选最快只在前 8 个里选，
 * 界面还对没测过的节点撒谎。现在并行度按候选数开（封顶 32，
 * 26 个一波全测），超过封顶分波、每波独立给满 5 秒，
 * 每个候选都真测过才许记超时。波数只在节点全死时才拉满，
 * 活节点一波约 2 秒就回，不陪等。
 */
internal data class NodeProbePlan(
    val parallelism: Int,
    val waveDeadlineMs: Long,
    val waves: Int
)

internal data class NodePick(
    val selection: Long,
    val store: Long = VpnConfigStore.generation(),
    val network: Long = NodeProbe.currentGeneration()
) {
    fun current(token: Long, version: Long = VpnConfigStore.generation()) = selection == token && store == version
}

internal fun nodeProbePlan(candidateCount: Int): NodeProbePlan {
    val count = candidateCount.coerceAtLeast(1)
    val parallelism = minOf(32, count)
    val waves = (count + parallelism - 1) / parallelism
    return NodeProbePlan(parallelism, 5_000L, waves)
}

object NodeProbe {

    /** 最近一次测速的延迟，界面直接读；切网就清，旧网的数字不冒充现在的。 */
    private val _latencies = MutableStateFlow<Map<String, Int?>>(emptyMap())
    val latencies: StateFlow<Map<String, Int?>> = _latencies.asStateFlow()

    /** 网络代次：测速中途切网，这批结果作废（见 WattRoute 同名机制）。 */
    private val generation = AtomicLong(0)

    @Synchronized
    fun clearLatencies() {
        generation.incrementAndGet()
        _latencies.value = emptyMap()
    }

    /** 删掉的配置别留着旧延迟，新导入的同名配置不能继承。 */
    @Synchronized
    fun pruneLatencies(validFileNames: Set<String>) {
        // 配置集合变了，正在测的旧批次作废，删掉的节点不能被旧结果写回
        generation.incrementAndGet()
        _latencies.value = _latencies.value.filterKeys { it in validFileNames }
    }

    /** 代次没变才发布，与 clearLatencies 同锁，切网旧结果回写不进来。 */
    @Synchronized
    internal fun publishIfCurrent(
        startedGeneration: Long,
        measured: Map<String, Int?>
    ): Map<String, Int?> {
        if (startedGeneration != generation.get()) return emptyMap()
        _latencies.value = measured
        return measured
    }

    internal fun currentGeneration(): Long = generation.get()

    /**
     * 并行测全部参选节点，返回 fileName → 延迟（null=超时），
     * 同时发布到 [latencies]。测速中途切了网返回空表：
     * 那是上一张网的答案，拿它换节点只会换错。
     * 阻塞调用，放 IO 线程。主机名先校验再喂 ping：
     * endpoint 来自导入的配置文件，以 - 开头会被 ping 当选项，必须挡。
     */
    fun probeAll(
        configs: List<VpnConfig>,
        startedGeneration: Long = generation.get(),
        onProgress: (Int) -> Unit = {}
    ): Map<String, Int?> {
        val candidates = nodeCandidates(configs)
        if (candidates.isEmpty()) return emptyMap()
        val plan = nodeProbePlan(candidates.size)
        val measured = LinkedHashMap<String, Int?>()
        try {
            // 分波测：每波候选同时起跑、独立 5 秒截止，上一波被
            // 取消后还没退干净的线程（TCP 连接最多再堵 1.5 秒）
            // 不许占着下一波的槽位，所以每波用自己的池子
            for (wave in candidates.chunked(plan.parallelism)) {
                if (generation.get() != startedGeneration || Thread.currentThread().isInterrupted) return emptyMap()
                val pool = Executors.newFixedThreadPool(wave.size) { r ->
                    Thread(r, "node-probe").apply { isDaemon = true }
                }
                try {
                    val completed = ExecutorCompletionService<Pair<String, Int?>>(pool)
                    val previous = measured.size
                    for (config in wave) {
                        measured[config.fileName] = null
                        completed.submit(Callable {
                            config.fileName to nodeProbeHost(config.endpoint)?.let { NetTools.pingMs(it) }
                        })
                    }
                    val deadline = System.nanoTime() +
                        TimeUnit.MILLISECONDS.toNanos(plan.waveDeadlineMs)
                    for (count in 1..wave.size) {
                        if (generation.get() != startedGeneration) return emptyMap()
                        val remaining = (deadline - System.nanoTime()).coerceAtLeast(0L)
                        val future = completed.poll(remaining, TimeUnit.NANOSECONDS)
                        if (future == null) {
                            onProgress(previous + wave.size)
                            break
                        }
                        val result = try {
                            future.get()
                        } catch (_: ExecutionException) {
                            null
                        } catch (_: CancellationException) {
                            null
                        }
                        if (result != null) measured[result.first] = result.second
                        onProgress(previous + count)
                    }
                } finally {
                    pool.shutdownNow()
                }
            }
            return publishIfCurrent(startedGeneration, measured)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return emptyMap()
        }
    }
}
