package anyfree.tools.wlan

/**
 * 全开状态订阅的代次门：同一时刻只许一条订阅活着。
 *
 * 原先靠一个可空引用判重：停掉旧订阅、马上起新订阅后，旧 connect
 * 的失败收尾或旧 disconnected 回调晚到，会把新订阅的引用清掉——
 * 新订阅还在跑却没人管得住它，下次启动又订一条，两条订阅一起喂
 * 抓包/流量/拦截计数，数字翻倍；或者引用被清后订阅其实已断，
 * 流量和抓包整场静默失效。给每条订阅发令牌，收尾和回调只认
 * 自己那块令牌，旧令牌一律不许碰新订阅的状态。
 */
internal class StatusClientGate {
    private var sequence = 0L
    private var active = 0L

    /** 领令牌开始一条订阅；已有订阅在跑/在连返回 null，不重复订。 */
    @Synchronized
    fun tryBegin(): Long? {
        if (active != 0L) return null
        active = ++sequence
        return active
    }

    @Synchronized
    fun isCurrent(token: Long): Boolean = token != 0L && active == token

    @Synchronized
    fun awaitingRetry(token: Long): Boolean = token != 0L && active == 0L && sequence == token

    /**
     * 这条订阅自己结束了（断开/连失败）：是当前订阅才清位并返回
     * true，调用方据此清引用/安排重连；旧订阅晚到的收尾返回
     * false，什么都不许碰。
     */
    @Synchronized
    fun finish(token: Long): Boolean {
        if (!isCurrent(token)) return false
        active = 0L
        return true
    }

    /** 主动停：作废当前令牌，之后旧回调全部失效。返回被停的令牌。 */
    @Synchronized
    fun stop(): Long? {
        val token = active.takeIf { it != 0L }
        active = 0L
        sequence++
        return token
    }
}

/**
 * 状态订阅断了的重连间隔：2 秒起翻倍、30 秒封顶。
 * 内核重载时订阅会断，原先要等下次启动/重载才重新订，期间流量、
 * 抓包、实际节点全是旧的或空的；但内核真挂了也不能每秒空转重连
 * 耗电。attempt 从 0 数，负数当 0。
 */
internal fun statusReconnectDelayMs(attempt: Int): Long {
    val shift = attempt.coerceIn(0, 4)
    return minOf(2_000L shl shift, 30_000L)
}

/**
 * 状态订阅连上的时限：连的是自己进程里的 command server，
 * 正常瞬间就该有 connected 回调。connect() 原生层挂住时
 * 既不返回也不回调，代次门一直被这条占着、重连永远排不上，
 * 流量/抓包/实际节点整场静默失效。10 秒没连上就判死：
 * 作废令牌走正常收尾+退避重连，旧 connect 之后真连上也
 * 是旧令牌，回调全被门挡下，不会双份计数。
 */
internal const val STATUS_CONNECT_TIMEOUT_MS = 10_000L
internal const val STATUS_INTERVAL_NANOS = 1_000_000_000L
internal const val STATUS_SILENCE_MS = 12_000L
private const val STATUS_DEEP_SLEEP_MS = 30_000L
private const val STATUS_WAKE_GRACE_MS = 3_000L

internal class StatusRecovery(private val retry: ElapsedTask, private val record: (RecoveryKind) -> Unit) {
    private var attempts = 0
    private var healthySince: Long? = null
    @Volatile var recovering = false
        private set

    fun lost(reconnect: () -> Unit) {
        if (retry.pending) return
        healthySince = null
        if (!recovering) record(RecoveryKind.STATUS_REPAIR)
        recovering = true
        retry.schedule(statusReconnectDelayMs(attempts)) { reconnect() }
        attempts = (attempts + 1).coerceAtMost(4)
    }

    fun pulse(uptimeMs: Long) {
        if (!recovering || retry.pending) return
        val start = healthySince
        if (start == null) healthySince = uptimeMs
        else if (uptimeMs - start >= STATUS_SILENCE_MS) {
            stop()
            record(RecoveryKind.STATUS_BACK)
        }
    }

    fun resume() = retry.resume()

    fun stop() {
        retry.cancel()
        healthySince = null
        recovering = false
        attempts = 0
    }
}

internal fun connectSubscription(connect: () -> Unit, onFailure: () -> Unit) {
    try {
        connect()
    } catch (_: Exception) {
        onFailure()
    }
}

/**
 * 一条订阅「连没连上」的竞态门：connected 回调和看门狗超时
 * 可能同时到，只许一边赢。超时先赢，迟到的 connected 不许
 * 把已判死的订阅救回来；connected 先赢，看门狗不许误杀。
 */
internal class StatusConnectGuard {
    private var token = 0L
    private var connected = false
    private var lastPulse = 0L
    private var lastElapsed = 0L
    private var wakeDeadline: Long? = null

    @Synchronized
    fun begin(token: Long) {
        this.token = token
        connected = false
        wakeDeadline = null
    }

    /** 这条订阅连上了；已被判死/被新订阅取代返回 false。 */
    @Synchronized
    fun markConnected(token: Long, uptimeMs: Long = 0L, elapsedMs: Long = uptimeMs): Boolean {
        if (this.token != token || token == 0L) return false
        if (connected) return true
        connected = true
        lastPulse = uptimeMs
        lastElapsed = elapsedMs
        return true
    }

    @Synchronized
    fun isConnected() = token != 0L && connected

    @Synchronized
    fun pulse(token: Long, uptimeMs: Long, elapsedMs: Long = uptimeMs): Boolean {
        if (this.token != token || !isConnected()) return false
        lastPulse = uptimeMs
        lastElapsed = elapsedMs
        wakeDeadline = null
        return true
    }

    @Synchronized
    fun afterSleep(uptimeMs: Long, elapsedMs: Long): Long? {
        if (!isConnected() || wakeDeadline != null) return null
        val slept = (elapsedMs - lastElapsed) - (uptimeMs - lastPulse)
        if (slept < STATUS_DEEP_SLEEP_MS) return null
        wakeDeadline = uptimeMs + STATUS_WAKE_GRACE_MS
        return token
    }

    @Synchronized
    fun remainingOrClaim(token: Long, uptimeMs: Long): Long? {
        if (this.token != token || token == 0L || !connected) return null
        val normal = STATUS_SILENCE_MS - (uptimeMs - lastPulse).coerceAtLeast(0L)
        val remaining = minOf(normal, wakeDeadline?.minus(uptimeMs) ?: normal)
        if (remaining > 0L) return remaining
        clear(token)
        return 0L
    }

    /**
     * 看门狗到点：还没连上才判死并返回 true（只判一次，
     * 判完清位，迟到的 connected 救不回来）；已连上或
     * 不是这条订阅返回 false，什么都不碰。
     */
    @Synchronized
    fun claimTimeout(token: Long): Boolean {
        if (this.token != token || token == 0L || connected) return false
        this.token = 0L
        return true
    }

    /** 订阅正常结束/主动停：清掉自己的记录，不碰新订阅的。 */
    @Synchronized
    fun clear(token: Long) {
        if (this.token == token) this.token = 0L
    }
}
