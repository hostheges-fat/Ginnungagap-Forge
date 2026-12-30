package anyfree.tools.wlan

/**
 * 全开模式的抓包：libbox 连接事件（CommandConnections）转成抓包记录。
 * 事件语义（sing-box daemon）：type 0=NEW（带完整连接，含所属应用）
 * 1=UPDATE 2=CLOSED
 * 首帧 reset=true 是已有连接的快照——快照只登记不计数，
 * 免得重连订阅把旧连接又抓一遍、拦截数翻倍。
 *
 * 只认得出的出站才记：direct=直连、wg/ovpn/vpn-auto=VPN、block/reject=已拦截。
 */

// 池内节点名 wg-0..wg-7：每条连接事件都要判，正则编译一次复用，
// 不在事件热路径上逐条现编译
private val wgPoolOutbound = Regex("(?:wg|peer)-\\d+")

/** 出站 → 抓包动作；认不出（如 dns 出站）返回 null，不记。纯函数。 */
fun singBoxCaptureAction(outbound: String, outboundType: String, rule: String): String? {
    val out = outbound.trim().lowercase()
    val type = outboundType.trim().lowercase()
    val ruleText = rule.trim().lowercase()
    return when {
        type == "block" || out == "block" ||
            ruleText.endsWith("reject") || ruleText.contains("=> reject") -> "已拦截"
        out == "direct" || type == "direct" -> "直连"
        // 单节点 wg-out、多节点池 vpn-auto（urltest）/wg-0..wg-7、OpenVPN
        out == "wg-out" || out == "ovpn-out" || out == "vpn-auto" ||
            wgPoolOutbound.matches(out) ||
            type == "wireguard" || type == "openvpn-client" ||
            type == "urltest" -> "VPN"
        else -> null
    }
}

/** 显示的主机：有域名用域名，没有用目标地址去掉端口。纯函数。 */
fun singBoxCaptureHost(domain: String, destination: String): String {
    val name = domain.trim().trimEnd('.')
    if (name.isNotEmpty()) return name
    val dest = destination.trim()
    return when {
        dest.startsWith("[") -> dest.substringAfter('[').substringBefore(']')
        dest.count { it == ':' } == 1 -> dest.substringBefore(':')
        else -> dest
    }
}

/**
 * 这条连接算不算一条抓包计数：与 [singBoxCaptureEntry] 造不造得出
 * 记录同一口径（动作认得出且主机非空）。抓包关着时只问这个计数，
 * 不造记录、不查应用名。纯函数。
 */
fun singBoxCaptureCountable(action: String?, domain: String, destination: String): Boolean =
    action != null && singBoxCaptureHost(domain, destination).isNotEmpty()

/** 一条连接事件 → 抓包记录；动作认不出或主机为空返回 null。纯函数。 */
fun singBoxCaptureEntry(
    timeMs: Long,
    domain: String,
    destination: String,
    network: String,
    protocol: String,
    outbound: String,
    outboundType: String,
    rule: String,
    app: String = "",
    connId: String = "",
    downBytes: Long = 0,
    upBytes: Long = 0
): CaptureEntry? {
    val action = singBoxCaptureAction(outbound, outboundType, rule) ?: return null
    val host = singBoxCaptureHost(domain, destination)
    if (host.isEmpty()) return null
    return CaptureEntry(
        timeMs = timeMs,
        host = host,
        qtype = protocol.trim().ifBlank { network.trim() }.uppercase(),
        action = action,
        reason = splitRouteReason(action, host, rule),
        upstream = destination.trim(),
        app = app.trim(),
        connId = connId,
        downBytes = downBytes.coerceAtLeast(0),
        upBytes = upBytes.coerceAtLeast(0)
    )
}

/**
 * 已见连接 ID 去重：同一连接的 UPDATE/CLOSED 不重复记，
 * 重连订阅的快照登记进来后也不会再冒充新连接。有界，防长跑涨内存。
 */
class SeenConnections(private val capacity: Int = 2000) {
    private val ids = LinkedHashSet<String>()

    /** 第一次见返回 true 并登记；空 ID 不去重（没法认，照记）。 */
    @Synchronized
    fun mark(id: String): Boolean {
        if (id.isEmpty()) return true
        if (!ids.add(id)) return false
        while (ids.size > capacity) {
            val oldest = ids.iterator()
            oldest.next()
            oldest.remove()
        }
        return true
    }
}

/**
 * 连接 ID → 动作（直连/VPN/已拦截）和已计流量。
 * 快照里的连接也登记（之后的增量是新流量，要算），存量不算。
 * 有界，防长跑涨内存；被挤掉的长连接后续增量记不到，如实少记不估算。
 */
class ConnActionRegistry(private val capacity: Int = 4000) {
    private data class Progress(val action: String, var down: Long, var up: Long)
    private val actions = LinkedHashMap<String, Progress>()

    @Synchronized
    fun register(id: String, action: String, down: Long = 0, up: Long = 0) {
        if (id.isEmpty()) return
        actions.remove(id)
        actions[id] = Progress(action, down.coerceAtLeast(0), up.coerceAtLeast(0))
        while (actions.size > capacity) {
            val oldest = actions.keys.iterator()
            oldest.next()
            oldest.remove()
        }
    }

    /** 查动作；closed=true 时顺手注销，连接结束了不再占位。 */
    @Synchronized
    fun actionFor(id: String, closed: Boolean): String? =
        (if (closed) actions.remove(id) else actions[id])?.action

    @Synchronized
    fun traffic(id: String, down: Long, up: Long, finalDown: Long? = null, finalUp: Long? = null): Pair<Long, Long> {
        val progress = actions[id] ?: return down.coerceAtLeast(0) to up.coerceAtLeast(0)
        val received = maxOf(0L, down, (finalDown ?: 0L).coerceAtLeast(0) - progress.down)
        val sent = maxOf(0L, up, (finalUp ?: 0L).coerceAtLeast(0) - progress.up)
        progress.down += received
        progress.up += sent
        return received to sent
    }
}
