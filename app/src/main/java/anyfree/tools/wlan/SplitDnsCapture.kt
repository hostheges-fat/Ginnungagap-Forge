package anyfree.tools.wlan

internal class SplitDnsCapture {
    private data class Query(val time: Long, val host: String, val type: String,
        val route: String = "", val reason: String = "", val resolver: String = "", val evaluating: Boolean = false)

    private val pending = LinkedHashMap<String, Query>()
    private var skipSnapshot = true
    private var recordingSession = -1L

    fun reset() {
        pending.clear()
        skipSnapshot = true
    }

    fun liveBatch(): Boolean {
        val live = !skipSnapshot
        skipSnapshot = false
        return live
    }

    fun beginSession(session: Long) {
        if (session != recordingSession) pending.clear()
        recordingSession = session
    }

    private fun lanReject(rule: String) = "domain_regex=^[^.]+$" in rule || "domain_suffix=[local lan home" in rule

    fun blockedWithoutRecording(line: String): Boolean = line.length <= 4096 &&
        "] dns: match[" in line && " => reject" in line && !lanReject(line)

    fun consume(line: String, now: Long): CaptureEntry? {
        if ("] dns: " !in line || line.length > 4096) return null
        val text = if ('\u001b' in line) color.replace(line, "") else line
        val event = prefix.find(text) ?: return null
        val id = event.groupValues[1]
        val body = text.substring(event.range.last + 1).trimEnd()
        if (body.startsWith("exchange ") && !body.startsWith("exchange failed for ")) {
            val question = questionPattern.matchEntire(body) ?: run { pending.remove(id); return null }
            pending.remove(id)
            if (pending.size >= 256) pending.remove(pending.keys.first())
            pending[id] = Query(now, question.groupValues[1].trimEnd('.'), question.groupValues[2])
            return null
        }
        val query = pending[id] ?: return null
        if (now - query.time !in 0L..30_000L) {
            pending.remove(id)
            return null
        }
        if (body.startsWith("match[")) {
            val rule = body.substringBefore(" => ")
            val action = body.substringAfter(" => ", "")
            if (action.startsWith("reject")) {
                pending.remove(id)
                if (lanReject(rule)) return CaptureEntry(now, query.host, query.type, "未发出", "本地规则",
                    reason = "内网名称不发往公网", dnsResult = CaptureResult.NO_LAN_DNS)
                return CaptureEntry(now, query.host, query.type, "已拦截", "本地规则",
                    reason = splitRouteReason("已拦截", query.host, rule), dnsResult = CaptureResult.BLOCKED)
            }
            val evaluating = action.startsWith("evaluate(")
            if (!evaluating && !action.startsWith("route(")) return null
            val server = action.substringAfter('(').substringBefore(')').substringBefore(',')
            val resolver = when (server) {
                "dns-remote" -> "VPN DNS"
                "dns-standby" -> "VPN 备用 DNS"
                "dns-direct" -> "直连 DNS"
                "dns-lan" -> "内网 DNS"
                "dns-watt" -> "优选 IP"
                else -> return null
            }
            val route = if (server == "dns-remote" || server == "dns-standby") "VPN" else "直连"
            val reason = if (resolver == "优选 IP") "使用优选地址" else splitRouteReason(route, query.host, rule)
            pending[id] = query.copy(route = route, reason = reason, resolver = resolver, evaluating = evaluating)
            return null
        }
        if (query.route.isEmpty()) return null
        val result = when {
            body.startsWith("exchange failed for ${query.host}. IN ${query.type}:", ignoreCase = true) -> {
                if (query.evaluating) return null
                if ("timeout" in body || "deadline exceeded" in body) CaptureResult.DNS_TIMEOUT else CaptureResult.DNS_ERROR
            }
            else -> {
                val answer = responsePattern.matchEntire(body) ?: return null
                if (!answer.groupValues[1].equals(query.host, ignoreCase = true)) return null
                if (query.evaluating && answer.groupValues[2] == "SERVFAIL") return null
                when (answer.groupValues[2]) {
                    "NOERROR" -> CaptureResult.DNS_ANSWER
                    "NXDOMAIN" -> CaptureResult.DNS_MISSING
                    "REFUSED" -> CaptureResult.DNS_REFUSED
                    else -> CaptureResult.DNS_ERROR
                }
            }
        }
        pending.remove(id)
        val upstream = if (body.startsWith("cached ") || body.startsWith("optimistic ")) "缓存" else query.resolver
        return CaptureEntry(now, query.host, query.type, query.route, upstream,
            reason = if (upstream == "缓存") "使用 DNS 缓存" else query.reason, dnsResult = result)
    }

    companion object {
        val color = Regex("\u001b\\[[0-9;]*m")
        val prefix = Regex("""\[(\d{1,10}) [^\]]{1,24}] dns: """)
        private val questionPattern = Regex("""exchange ([a-zA-Z0-9_.-]{1,253})\. IN ([A-Z0-9]{1,16})""")
        val responsePattern = Regex("""(?:exchanged|cached|optimistic) ([a-zA-Z0-9_.-]{1,253}) ([A-Z]+) -?\d+""")
    }
}

internal class ExitDnsWatch(val index: Int) {
    private data class Attempt(val started: Long, var standby: Boolean = false)

    private val pending = LinkedHashMap<String, Attempt>()
    private var firstFailure: Long? = null
    private var stalled = false

    fun observe(line: String, nowMs: Long): Boolean? {
        if (line.length > 4096 || "] dns: " !in line) return null
        val text = if ('\u001b' in line) SplitDnsCapture.color.replace(line, "") else line
        val event = SplitDnsCapture.prefix.find(text) ?: return null
        val id = event.groupValues[1]
        val body = text.substring(event.range.last + 1).trimEnd()
        if (body.startsWith("match[") && " => evaluate(dns-remote," in body) {
            if (pending.size >= 128) pending.remove(pending.keys.first())
            pending[id] = Attempt(nowMs)
            return null
        }
        val request = pending[id] ?: return null
        if (nowMs - request.started !in 0..10_000L || (body.startsWith("exchange ") && !body.startsWith("exchange failed for "))) {
            pending.remove(id)
            return null
        }
        if (body.startsWith("match[") && " => route(dns-standby," in body) {
            request.standby = true
            return null
        }
        val response = SplitDnsCapture.responsePattern.matchEntire(body)
        if (response != null) {
            val code = response.groupValues[2]
            if (code != "SERVFAIL" || request.standby) pending.remove(id)
            if (!body.startsWith("exchanged ") || (code != "NOERROR" && code != "NXDOMAIN")) return null
            firstFailure = null
            if (!stalled) return null
            stalled = false
            return true
        }
        if (!request.standby || !body.startsWith("exchange failed for ")) return null
        pending.remove(id)
        if (stalled || "context canceled" in body) return null
        val previous = firstFailure
        firstFailure = nowMs
        if (previous == null || nowMs - previous !in 0..15_000L) return null
        stalled = true
        return false
    }
}
