package anyfree.tools.wlan

internal class ExitTrafficWatch(val index: Int) {
    private data class Request(val target: Int, val started: Long, var replied: Boolean = false)

    private val peer = "peer-$index"
    private val pending = LinkedHashMap<String, Request>()
    private var repliedAt: Long? = null
    private var previousTick: Long? = null
    private var previousState = State.WAITING

    enum class State { WAITING, REPLIED, STALLED }

    @Synchronized
    fun opened(id: String, outbound: String, network: String, protocol: String, destination: String,
        domain: String, down: Long, nowMs: Long) {
        if (id.isBlank() || outbound != peer || network != "tcp" || (protocol != "tls" && protocol != "http")) return
        if (!destination.endsWith(":443") && !destination.endsWith(":80")) return
        val target = domain.ifBlank { destination.substringBeforeLast(':') }.trimEnd('.').lowercase()
        if (target.isBlank()) return
        if (pending.size >= 128) pending.remove(pending.keys.first())
        pending[id] = Request(target.hashCode(), nowMs)
        if (down > 0) progress(id, down, false, nowMs)
    }

    @Synchronized
    fun progress(id: String, down: Long, closed: Boolean, nowMs: Long) {
        val request = pending[id] ?: return
        if (down > 0) {
            repliedAt = nowMs
            request.replied = true
        }
        if (closed) pending.remove(id)
    }

    @Synchronized
    fun tick(nowMs: Long): State? {
        if (previousTick?.let { nowMs - it !in 0..4_000L } == true) pending.clear()
        previousTick = nowMs
        pending.values.removeAll { !it.replied && nowMs - it.started !in 0..20_000L }
        var first: Int? = null
        val stalled = pending.values.any { request ->
            if (request.replied || request.started <= (repliedAt ?: -1L) || nowMs - request.started < 6_000L) return@any false
            if (first == null) first = request.target
            request.target != first
        }
        val state = when {
            stalled -> {
                repliedAt = null
                State.STALLED
            }
            repliedAt?.let { nowMs - it in 0..30_000L } == true -> State.REPLIED
            else -> State.WAITING
        }
        if (state == previousState) return null
        previousState = state
        return state
    }
}
