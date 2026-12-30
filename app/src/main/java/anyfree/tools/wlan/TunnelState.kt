package anyfree.tools.wlan

import android.content.Context
import android.content.SharedPreferences
import anyfree.tools.core.normalizeHostName
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

/**
 * 一条抓包记录，只记域名级信息，不存包内容。
 * 标不可变给界面跳过重组用：字段全是 val，answers 构造后
 * 没人改（parseAnswers 返回后只读、copy 共享同一份），
 * 流量更新走 copy 出新记录，旧记录纹丝不动。
 */
@Immutable
data class CaptureEntry(
    val timeMs: Long,
    val host: String,
    val qtype: String,
    val action: String,
    val upstream: String,
    val latencyMs: Int = -1, // -1 表示没测（本地拦截）
    val answers: List<String> = emptyList(),
    /** 全开模式才认得出是哪个应用发的；直连 DNS 模式认不出，留空不编。 */
    val app: String = "",
    /** 全开连接 ID，UPDATE/CLOSED 事件靠它把流量增量记回这一条。 */
    val connId: String = "",
    val downBytes: Long = 0,
    val upBytes: Long = 0,
    /** 进抓包列表时 TunnelState 发的序号，界面靠它认行；没进列表为 0。 */
    val id: Long = 0,
    val reason: String = "",
    val dnsResult: CaptureResult? = null,
    val closed: Boolean = false,
    val responseRoute: String? = null
) {
    val route: String get() = when {
        responseRoute != null -> responseRoute
        action == "已拦截" -> "未发出"
        upstream == "缓存" -> "本地缓存"
        upstream == "优选 IP" || dnsResult == CaptureResult.PREFER_IPV4 || dnsResult == CaptureResult.PREFER_ADDRESS -> "本地应答"
        action == "放行" || action == "优选" || action == "失败" -> "直连"
        else -> action
    }
    val result: CaptureResult get() = when {
        action == "已拦截" -> CaptureResult.BLOCKED
        dnsResult != null -> dnsResult
        action == "失败" -> CaptureResult.DNS_TIMEOUT
        answers.isNotEmpty() -> CaptureResult.RESOLVED
        downBytes > 0 -> CaptureResult.REPLIED
        closed -> CaptureResult.NO_REPLY
        else -> CaptureResult.WAITING
    }
    // 构造时算一次：原先每行每次重组都新建 SimpleDateFormat 现格式化，
    // 抓包页挂着流量一直进时 100 行反复建格式化器，纯属白耗。
    val timeText: String =
        formatCaptureTime(timeMs, TimeZone.getDefault().getOffset(timeMs))
}

/** HH:mm:ss 纯算术（offsetMs 是该时刻的本地时区偏移，含夏令时）。纯函数。 */
fun formatCaptureTime(timeMs: Long, offsetMs: Int): String {
    val localMs = Math.floorMod(timeMs + offsetMs, 86_400_000L)
    fun two(value: Long): String = if (value < 10) "0$value" else value.toString()
    return two(localMs / 3_600_000) + ":" +
        two(localMs / 60_000 % 60) + ":" +
        two(localMs / 1_000 % 60)
}

/** 流量增量累加到 connId 对应的那条；负增量当 0，找不到原样返回。纯函数。 */
fun captureEntriesWithTraffic(
    entries: List<CaptureEntry>,
    connId: String,
    downDelta: Long,
    upDelta: Long
): List<CaptureEntry> =
    captureEntriesWithTrafficBatch(entries, mapOf(connId to (downDelta to upDelta)))

/**
 * 一批流量增量一次累加：libbox 一次回调带几十条连接事件，原先逐条
 * 扫 500 行列表、整表拷贝、发一次状态流，抓包页挂着时每秒几十次
 * 全表重组。现整批只扫一遍、只拷一遍、只发一次；一条都没对上
 * （没开抓包/已挤出）原样返回不发。负增量当 0。纯函数。
 */
fun captureEntriesWithTrafficBatch(
    entries: List<CaptureEntry>,
    deltas: Map<String, Pair<Long, Long>>,
    closedIds: Set<String> = emptySet()
): List<CaptureEntry> {
    if (entries.isEmpty() || deltas.isEmpty() && closedIds.isEmpty()) return entries
    var changed = false
    val updated = entries.map { entry ->
        if (entry.connId.isEmpty() || entry.closed) return@map entry
        val delta = deltas[entry.connId]
        val closed = entry.connId in closedIds
        val down = delta?.first?.coerceAtLeast(0) ?: 0L
        val up = delta?.second?.coerceAtLeast(0) ?: 0L
        if (down == 0L && up == 0L && !closed) entry else {
            changed = true
            entry.copy(
                downBytes = entry.downBytes + down,
                upBytes = entry.upBytes + up,
                closed = closed
            )
        }
    }
    return if (changed) updated else entries
}

/**
 * 流量最多的应用（下+上）；没有应用归属或还没流量返回 null，不编。纯函数。
 * 单遍汇总：原先 filter+groupBy+mapValues 给每个应用各造一份子列表，
 * 统计页开着时每批流量事件都陪着整表分组。并列时先出现的应用赢，
 * 与原 groupBy 的键序一致。
 */
fun topCaptureApp(entries: List<CaptureEntry>): Pair<String, Long>? {
    val totals = LinkedHashMap<String, Long>()
    for (entry in entries) {
        if (entry.app.isEmpty()) continue
        totals[entry.app] =
            (totals[entry.app] ?: 0L) + entry.downBytes + entry.upBytes
    }
    return totals.entries
        .filter { it.value > 0 }
        .maxByOrNull { it.value }
        ?.toPair()
}

/**
 * 抓包列表筛选：动作精确对、关键词认域名和应用名（不分大小写）。
 * 主列表和统计二级页共用一份口径，免得两边筛出的条数对不上。纯函数。
 */
fun filterCaptureEntries(
    entries: List<CaptureEntry>,
    filter: String,
    keyword: String
): List<CaptureEntry> {
    val kw = keyword.trim()
    return entries.filter { entry ->
        val matches = when (filter) {
            "全部" -> true
            "VPN" -> entry.route == "VPN"
            "直连" -> entry.route == "直连" || entry.route == "临时直连"
            "DNS" -> entry.dnsResult != null
            "本地缓存" -> entry.route == "本地缓存"
            "未见回包" -> entry.result == CaptureResult.NO_REPLY
            "未通或出错", "未见回复或异常" -> entry.result.problem
            "有回复", "连接有回复" -> entry.result == CaptureResult.REPLIED
            else -> entry.action == filter
        }
        matches &&
            (kw.isEmpty() ||
                entry.host.contains(kw, ignoreCase = true) ||
                entry.app.contains(kw, ignoreCase = true))
    }
}

enum class EngineStatus(val label: String) {
    STOPPED("未开启"),
    STARTING("开启中"),
    RUNNING("运行中"),
    FAILED("开启失败")
}

/**
 * 本地通道的共享状态。服务写，界面读。
 * 安卓只能开一个 VPN，所以拦截、直连分流、抓包全走这一条通道。
 */
object TunnelState {
    private val _status = MutableStateFlow(EngineStatus.STOPPED)
    val status: StateFlow<EngineStatus> = _status.asStateFlow()
    internal val filter = MutableStateFlow(FilterRoute())

    private val _entries = MutableStateFlow<List<CaptureEntry>>(emptyList())
    val entries: StateFlow<List<CaptureEntry>> = _entries.asStateFlow()

    // 列表空不空单独一份布尔流：抓包页状态行只关心这个，
    // 原先跟着整份 entries 收集，每批流量增量（列表换新表但
    // 空不空没变）也陪着重组。只在真变空/变有时才发。
    private val _hasEntries = MutableStateFlow(false)
    val hasEntries: StateFlow<Boolean> = _hasEntries.asStateFlow()
    private val entriesLock = Any()

    private val _blockedCount = MutableStateFlow(0)
    val blockedCount: StateFlow<Int> = _blockedCount.asStateFlow()

    private val _queryCount = MutableStateFlow(0)
    val queryCount: StateFlow<Int> = _queryCount.asStateFlow()

    @Volatile
    var lastError: String = ""
        private set

    // 抓包行序号：新记录插到列表头时界面靠它认出哪行是哪行，
    // 不用把下面 100 行全部当新行重组。只增不重置，清列表也不
    // 复用旧号，免得新旧两条撞号。
    private val nextEntryId = AtomicLong(0)

    fun setStatus(status: EngineStatus, error: String = "") {
        lastError = error
        if (status != EngineStatus.RUNNING) filter.value = FilterRoute()
        _status.value = status
    }

    /**
     * 计数始终记，列表只在开启抓包时记。
     * 之前计数绑在抓包开关上，关抓包时拦截数不动，是 bug。
     */
    fun addEntry(entry: CaptureEntry, keepInList: Boolean = true) =
        addEntries(listOf(entry), keepInList)

    /**
     * 一批记录一次进列表：全开一次回调几十条新连接时，计数和列表
     * 各只更新一次，不逐条发状态流逼界面重组。顺序与逐条加一致：
     * 后到的排前面，序号按到达顺序发。
     */
    /**
     * 只计数不记记录：抓包关着时调用方不必为计数造 CaptureEntry
     * （直连还要白解析应答 IP、全开还要查应用名），计数口径不变。
     * 并发下原子累加，负数当 0 不倒扣。
     */
    fun recordCounts(total: Int, blocked: Int) {
        if (total > 0) _queryCount.update { it + total }
        if (blocked > 0) _blockedCount.update { it + blocked }
    }

    fun addEntries(newEntries: List<CaptureEntry>, keepInList: Boolean = true) {
        if (newEntries.isEmpty()) return
        // 直连通道 24 个处理线程、全开连接事件并发进来：
        // 普通 += / 读改写会互相覆盖，拦截数和抓包记录悄悄丢。
        // update 是原子读改写，计数和列表都不能丢。
        recordCounts(
            newEntries.size,
            newEntries.count { it.action == "已拦截" }
        )
        if (keepInList) {
            val numbered = newEntries.map {
                it.copy(id = nextEntryId.incrementAndGet())
            }
            // 列表与 hasEntries 同锁更新：并发清空插进来时
            // 布尔不能和列表对不上（状态行会撒谎）
            synchronized(entriesLock) {
            _entries.update { current ->
                // 一次分配拼好新表，不造中间表；新一批倒序压到表头，
                // 与逐条 prepend 的结果一模一样，总数封顶 500。
                ArrayList<CaptureEntry>(
                    minOf(500, current.size + numbered.size)
                ).apply {
                    for (i in numbered.lastIndex downTo 0) {
                        if (size >= 500) break
                        add(numbered[i])
                    }
                    addAll(current.subList(0, minOf(500 - size, current.size)))
                }
            }
            _hasEntries.value = true
            }
        }
    }

    /** 连接流量增量记回对应记录；记录不在列表里（没开抓包/已挤出）就丢弃。 */
    fun addTraffic(connId: String, downDelta: Long, upDelta: Long) {
        if (connId.isEmpty() || (downDelta <= 0 && upDelta <= 0)) return
        addTrafficBatch(mapOf(connId to (downDelta to upDelta)))
    }

    /** 一批连接流量增量一次记回，整批只发一次状态流（见纯函数）。 */
    fun addTrafficBatch(deltas: Map<String, Pair<Long, Long>>, closedIds: Set<String> = emptySet()) {
        if (deltas.isEmpty() && closedIds.isEmpty()) return
        _entries.update { captureEntriesWithTrafficBatch(it, deltas, closedIds) }
    }

    fun clearEntries() {
        synchronized(entriesLock) {
            _entries.value = emptyList()
            _hasEntries.value = false
        }
    }

    fun resetCounters() {
        _blockedCount.value = 0
        _queryCount.value = 0
    }
}

/**
 * 开关值的内存缓存：直连通道每条 DNS 查询都要读拦截/抓包开关，
 * 非直连还要读不用 VPN/上游设置，原先每次都走 getSharedPreferences
 * + SharedPreferences 的同步锁，24 个处理线程在同一把锁上排队。
 * 这几个键只经 EnginePrefs 的 setter 写（备份恢复也走 setter），
 * 缓存一份 volatile 值、setter 同步更新，改完立刻生效的语义不变；
 * 首次读才从盘上加载一次，加载持锁防并发首查重复读。
 */
internal class EnginePrefCache {
    class Values(
        adBlock: Boolean,
        capture: Boolean,
        upstreamDns: String,
        vpnDisabled: Boolean,
        fallback: Boolean = false
    ) {
        val fallback = MutableStateFlow(fallback)
        val filter = MutableStateFlow(adBlock)
        var adBlock: Boolean
            get() = filter.value
            set(enabled) { filter.value = enabled }
        val recording = MutableStateFlow(capture)
        var capture: Boolean
            get() = recording.value
            set(enabled) { recording.value = enabled }
        @Volatile var upstreamDns: String = upstreamDns
        val direct = MutableStateFlow(vpnDisabled)
        var vpnDisabled: Boolean
            get() = direct.value
            set(disabled) { direct.value = disabled }
    }

    @Volatile private var values: Values? = null

    fun get(load: () -> Values): Values =
        values ?: synchronized(this) {
            values ?: load().also { values = it }
        }
}

/** 开关和选项都存这里，服务每次查询现读缓存值，改完立即生效不用重启。 */
object EnginePrefs {
    // 开关类：内存缓存同步更新立刻生效，commit 排后台串行写（见
    // PrefsWriter），点开关不再在主线程 fsync 卡动画。恢复记录
    // last_engine 例外，仍同步 commit：丢了会改变重启后行为，
    // 且它只在引擎启停时写、不在开关动画路径上。
    private val lastEngineLock = Any()
    private val cache = EnginePrefCache()

    private fun prefs(context: Context) =
        context.getSharedPreferences("anyfree", Context.MODE_PRIVATE)

    private fun values(context: Context): EnginePrefCache.Values =
        cache.get {
            val prefs = prefs(context)
            EnginePrefCache.Values(
                adBlock = prefs.getBoolean("adblock", true),
                capture = prefs.getBoolean("capture", false),
                upstreamDns = prefs.getString("upstream_dns", "223.5.5.5")
                    .orEmpty().ifBlank { "223.5.5.5" },
                vpnDisabled = prefs.getBoolean("vpn_disabled", false),
                fallback = lastEngine(context) == LastEngine.LOCAL && prefs.getBoolean("fallback", false)
            )
        }

    fun adBlockEnabled(context: Context): Boolean = values(context).adBlock

    internal fun filterState(context: Context): StateFlow<Boolean> = values(context).filter
    internal fun directState(context: Context): StateFlow<Boolean> = values(context).direct
    internal fun fallbackState(context: Context): StateFlow<Boolean> = values(context).fallback

    fun setAdBlockEnabled(context: Context, enabled: Boolean) {
        values(context).adBlock = enabled
        val app = context.applicationContext
        RootBlock.refresh(app, offer = enabled)
        PrefsWriter.enqueue("adblock") {
            prefs(app).edit().putBoolean("adblock", enabled).commit()
        }
    }

    fun captureEnabled(context: Context): Boolean = values(context).capture
    internal fun recordingState(context: Context): StateFlow<Boolean> = values(context).recording
    internal val recordingSession = java.util.concurrent.atomic.AtomicLong()

    fun setCaptureEnabled(context: Context, enabled: Boolean) {
        if (enabled == captureEnabled(context)) return
        recordingSession.incrementAndGet()
        values(context).capture = enabled
        val app = context.applicationContext
        PrefsWriter.enqueue("capture") {
            prefs(app).edit().putBoolean("capture", enabled).commit()
        }
    }

    /** 直连模式上游 DNS。默认阿里，界面可切腾讯/运营商自动（空=223.5.5.5）。 */
    fun upstreamDns(context: Context): String = values(context).upstreamDns

    fun setUpstreamDns(context: Context, dns: String) {
        values(context).upstreamDns = dns.ifBlank { "223.5.5.5" }
        val app = context.applicationContext
        PrefsWriter.enqueue("upstream_dns") {
            prefs(app).edit().putString("upstream_dns", dns).commit()
        }
    }

    /**
     * 不用 VPN：连接页的例外开关（支付、节点抽风、抓包）。
     * 默认关，一键优化自动选：有 WireGuard 配置就全开，没有就直连+拦截。
     */
    fun vpnDisabled(context: Context): Boolean = values(context).vpnDisabled

    fun preferDirectSites(context: Context): Boolean = prefs(context).getBoolean("prefer_direct_sites", false)

    fun setPreferDirectSites(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("prefer_direct_sites", enabled).apply()
    }

    fun setVpnDisabled(context: Context, disabled: Boolean) {
        values(context).vpnDisabled = disabled
        if (disabled) clearFallback(context)
        val app = context.applicationContext
        PrefsWriter.enqueue("vpn_disabled") {
            prefs(app).edit().putBoolean("vpn_disabled", disabled).commit()
        }
    }

    /**
     * 上次开着的引擎，保活用：开机或重开 app 时照着恢复。
     * 只在真开起来后记，手动关闭、被其他 VPN 顶掉、开启失败时清。
     */
    fun lastEngine(context: Context): LastEngine =
        LastEngine.from(prefs(context).getString("last_engine", null))

    internal fun observeLastEngine(context: Context, changed: (LastEngine) -> Unit): () -> Unit {
        val store = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "last_engine" || key == null) changed(lastEngine(context))
        }
        store.registerOnSharedPreferenceChangeListener(listener)
        changed(lastEngine(context))
        return { store.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun inFallback(context: Context): Boolean = values(context).fallback.value

    fun clearFallback(context: Context) = synchronized(lastEngineLock) {
        if (inFallback(context)) {
            values(context).fallback.value = false
            prefs(context).edit().remove("fallback").apply()
        }
    }

    fun setLastEngine(context: Context, engine: LastEngine, fallback: Boolean = false) {
        // 与 clearLastEngineIf 同锁：旧引擎异步关闭的「读-判-删」不能
        // 插进新引擎刚写下的记录中间把它删掉。
        synchronized(lastEngineLock) {
            val recovering = fallback && engine == LastEngine.LOCAL && !vpnDisabled(context)
            values(context).fallback.value = recovering
            prefs(context).edit().putString("last_engine", engine.name)
                .putBoolean("fallback", recovering).commit()
        }
    }

    /**
     * 只清自己那条记录。两个引擎互斥切换时，旧引擎的关闭是异步的，
     * 无条件清会把新引擎刚记下的恢复记录误删。
     */
    fun clearLastEngineIf(context: Context, engine: LastEngine) {
        synchronized(lastEngineLock) {
            if (lastEngine(context) == engine) {
                values(context).fallback.value = false
                prefs(context).edit().remove("last_engine").remove("fallback").commit()
            }
        }
    }
}

enum class LastEngine {
    NONE, LOCAL, WIREGUARD, SINGBOX;

    companion object {
        fun from(value: String?): LastEngine =
            entries.firstOrNull { it.name == value } ?: NONE
    }
}

/**
 * Watt 式直连名单：这些域名走直连 DNS 解析，不绕。
 * 后续接 IP 测速选路时，在这里加优选 IP 覆盖。
 */
object DirectRules {
    /** 全开分流也用同一份名单：直连模式走 Watt 优选，全开直连不进 VPN。 */
    val suffixes = listOf(
        // GitHub 全家：网页、下载、容器镜像、Pages、在线编辑器
        "github.com", "githubusercontent.com", "githubassets.com", "github.io",
        "ghcr.io", "github.dev",
        // Steam 全家：商店、社区、下载 CDN、游戏服
        "steampowered.com", "steamcommunity.com", "steamstatic.com",
        "steamcontent.com", "steamchina.com", "steamusercontent.com",
        "steamgames.com", "steamserver.net",
        // 微软：系统更新、账号、Office、Xbox、Bing
        "microsoft.com", "windowsupdate.com", "microsoftonline.com",
        "office.com", "live.com", "outlook.com", "xbox.com", "xboxlive.com",
        "bing.com", "visualstudio.com",
        // 苹果：系统、iCloud、App Store 静态资源
        "apple.com", "icloud.com", "mzstatic.com", "itunes.com",
        // 开发包源：内地可直连，下载慢多半是选到了烂 IP
        "npmjs.org", "pypi.org", "pythonhosted.org", "gitlab.com"
    )

    // 带点后缀预先拼好：每条 DNS 查询都判一遍，原先逐条现拼
    // ".$suffix" 字符串，三十几条就是三十几次小分配
    private val dottedSuffixes: List<String> = suffixes.map { ".$it" }

    fun isDirect(host: String): Boolean {
        val h = normalizeHostName(host)
        return suffixes.indices.any {
            h == suffixes[it] || h.endsWith(dottedSuffixes[it])
        }
    }

    /**
     * 直连域名的 HTTPS/SVCB（64/65）查询要不要本地回 NODATA。
     * 这类记录带 ipv4hint/ipv6hint，浏览器拿到就按提示 IP 直连，
     * 绕过 Watt 优选的 A 记录，测速选路白做。回 NODATA 后浏览器
     * 退回 A/AAAA，优选才生效。非直连域名不动：ECH 还能藏 SNI。
     */
    fun suppressSvcb(host: String, qtype: Int): Boolean =
        suppressSvcb(isDirect(host), qtype)

    /** 调用方已判过直连时用这个，不把名单再扫一遍。 */
    fun suppressSvcb(direct: Boolean, qtype: Int): Boolean =
        direct && (qtype == 64 || qtype == 65)

    /**
     * 直连域名的 AAAA 要不要本地回 NODATA。
     * Watt 优选只测 IPv4：双栈网络下系统优先用 AAAA 拿到的 IPv6，
     * 优选 IP 再快也轮不上（全开的 hosts DNS 已这样处理，直连通道
     * 原先漏了）。但只在手里有新鲜优选 IP 时才压：没有优选还压
     * AAAA 等于白白砍掉一条路，IPv6 本来可能更快。优选过期后
     * AAAA 自动恢复，不烘死。
     */
    fun suppressAaaa(host: String, qtype: Int, hasPreferredIp: Boolean): Boolean =
        suppressAaaa(isDirect(host), qtype, hasPreferredIp)

    /** 调用方已判过直连时用这个，不把名单再扫一遍。 */
    fun suppressAaaa(direct: Boolean, qtype: Int, hasPreferredIp: Boolean): Boolean =
        direct && qtype == 28 && hasPreferredIp
}
