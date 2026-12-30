package anyfree.tools.wlan

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.URL
import java.net.URLEncoder

/**
 * 中兴路由器本地接口：探查 + 登录 + 一键切信道 + 重启。
 *
 * 线索来自中兴智慧生活 dex 字符串（只学功能不抄代码，详见 ZTE_ROUTER.md）：
 * 本地入口 http://zte.home，页面走 /getpage.lua?pid=1005&nextpage=...
 * （Control_SSID_ByApp.lua、Internet_Wlan_Profile_lua.lua 等）。
 *
 * 地址只认当前 WiFi/有线网络的系统网关（LinkProperties 默认路由，
 * DhcpInfo 兜底）：不拿写死的常见网关地址挨个试，zte.home 没解析
 * 确认等于网关就不算数，确认了也归一成网关 IP 发请求，免得主机名
 * 二次解析被换掉。所有请求、跳转、表单 action 必须与网关同主机
 * 同端口，跨主机一律放弃；含密码的表单只许 POST，密码不进 URL。
 *
 * 切信道不猜中兴私有参数：走路由器自己的网页表单。登录表单、无线设置
 * 表单都从页面现解析，提交时原样带回页面给的隐藏字段和其它设置，
 * 只改信道字段的值。页面里找不到信道选项就停下如实说，不乱提交。
 * 重启同理：登录后顺着管理页链接找写明「重启/reboot/restart」的表单
 * 按钮才提交，恢复出厂、重启无线一律不碰，找不到就如实说未操作。
 *
 * 密码只在用户当场输入后用一次：不存盘、不进日志、不进结果文案。
 * 会话 cookie 只活在内存里，用完即弃。
 */
data class RouterProbe(
    val address: String,
    val reachable: Boolean,
    val detail: String,
    val isGateway: Boolean = false
)

/** 登录表单结构。只存字段名，绝不存值（隐藏令牌的值也不存）。 */
data class LoginForm(
    val action: String,
    val method: String,
    val fieldNames: List<String>,
    val passwordField: String,
    val hiddenFieldNames: List<String>
)

/** 切信道/重启的结果。message 是给人看的一句话，不含密码和令牌。 */
data class RouterApplyResult(val ok: Boolean, val message: String)

/** 网页表单的一个字段。value 只在内存会话里用，不落盘不展示。 */
internal data class HtmlField(
    val name: String,
    val id: String = "",
    val type: String = "text",
    val value: String = "",
    val options: List<String> = emptyList(),
    val checked: Boolean = false,
    /** 按钮上写的字（submit 的 value / button 的文本），认重启按钮用。 */
    val label: String = ""
)

internal data class HtmlForm(
    val action: String,
    val method: String,
    val fields: List<HtmlField>
)

/** 信道表单提交体：原样保留其它字段，只换信道。changedBands 记改了哪几频。 */
internal data class ChannelSubmission(
    val body: Map<String, String>,
    val changedBands: Set<String>
)

object ZteRouter {

    // 整次操作共用一个截止时刻：单次读超时挡不住滴水慢发
    // （每几秒给一小口，读超时永不触发），路由器抽风时
    // 「探测中/切换中/重启中」能挂到天荒地老、密码也一直
    // 留在界面状态里。局域网页面正常一秒内回来，预算给足。
    private const val PROBE_BUDGET_NANOS = 30_000_000_000L
    private const val OPERATION_BUDGET_NANOS = 60_000_000_000L

    private val wlanPages = listOf(
        "/getpage.lua?pid=1005&nextpage=Internet_Wlan_Profile_lua.lua",
        "/getpage.lua?pid=1005&nextpage=Control_SSID_ByApp.lua",
        "/getpage.lua?pid=1005&nextpage=Internet_Wlan_ListAP_lua.lua"
    )

    /** 国内 5GHz 常用信道。推荐算法给的都在这范围，提交前再挡一道。 */
    private val channels5 = setOf(
        36, 40, 44, 48, 52, 56, 60, 64, 100, 104, 108, 112, 116, 120,
        124, 128, 132, 136, 140, 144, 149, 153, 157, 161, 165
    )

    /**
     * 候选只剩当前网关一个：系统给不出网关就返回空，绝不退回写死的
     * 常见地址挨个试——谁先回带密码框的页面就把管理密码发给谁，正是
     * 要堵的洞。zte.home 在这里不做 DNS 解析（调用方有在主线程的），
     * 未解析确认等于网关，按规则被过滤掉；真确认了也只用网关 IP。
     */
    fun gatewayCandidates(context: Context): List<String> {
        val gateway = currentGateway(context)
        return confirmedCandidates(gateway, listOfNotNull(gateway, "zte.home"))
    }

    /** 当前 WiFi/有线网络的网关。读不到返回 null，不猜。 */
    private fun currentGateway(context: Context): String? =
        linkPropertiesGateway(context) ?: dhcpGateway(context)

    /**
     * 从底层网络的 LinkProperties 默认路由取 IPv4 网关。通道开着时
     * 默认网络是自己的 VPN，所以只看非 VPN 的 WiFi/有线网络，
     * WiFi 优先、已验证连通优先（口径同 LanDns）。
     */
    private fun linkPropertiesGateway(context: Context): String? {
        val connectivity = context.applicationContext
            .getSystemService(ConnectivityManager::class.java) ?: return null
        return runCatching {
            connectivity.allNetworks.mapNotNull { network ->
                val capabilities = connectivity.getNetworkCapabilities(network)
                    ?: return@mapNotNull null
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return@mapNotNull null
                }
                val wifi = capabilities
                    .hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val ethernet = capabilities
                    .hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (!wifi && !ethernet) return@mapNotNull null
                val link = connectivity.getLinkProperties(network)
                    ?: return@mapNotNull null
                val gateway = link.routes.firstOrNull { route ->
                    route.isDefaultRoute && route.gateway is Inet4Address
                }?.gateway?.hostAddress?.takeIf { isUsableIpv4(it) }
                    ?: return@mapNotNull null
                Triple(
                    wifi,
                    capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED
                    ),
                    gateway
                )
            }.sortedWith(
                compareByDescending<Triple<Boolean, Boolean, String>> { it.first }
                    .thenByDescending { it.second }
            ).firstOrNull()?.third
        }.getOrNull()?.takeIf { isUsableIpv4(it) }
    }

    private fun dhcpGateway(context: Context): String? {
        val manager = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        @Suppress("DEPRECATION")
        val gateway = manager.dhcpInfo?.gateway ?: return null
        if (gateway == 0) return null
        return listOf(
            gateway and 0xff, gateway shr 8 and 0xff,
            gateway shr 16 and 0xff, gateway shr 24 and 0xff
        ).joinToString(".").takeIf { isUsableIpv4(it) }
    }

    /** 是不是能当网关用的 IPv4 字面量（排除 0/回环/组播/广播）。纯函数。 */
    internal fun isUsableIpv4(value: String): Boolean {
        val parts = value.split(".")
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            if (part.isEmpty() || part.length > 3 ||
                !part.all { it.isDigit() } ||
                (part.length > 1 && part.startsWith("0"))
            ) return false
            part.toIntOrNull() ?: return false
        }
        if (octets.any { it !in 0..255 }) return false
        return octets[0] in 1..223 && octets[0] != 127 &&
            octets != listOf(255, 255, 255, 255)
    }

    /**
     * 候选地址算不算已确认的自家网关：与网关严格相等才算；主机名
     * （如 zte.home）必须解析结果严格等于网关才算，未解析或解析到
     * 别处一律不算；别的 IP 字面量永远不算，哪怕调用方声称它解析
     * 到了网关。网关未知时谁都不算。纯函数。
     */
    internal fun isConfirmedGatewayCandidate(
        candidate: String,
        gateway: String?,
        resolvedAddress: String? = null
    ): Boolean {
        if (gateway.isNullOrBlank() || candidate.isBlank()) return false
        if (candidate.equals(gateway, ignoreCase = true)) return true
        if (isUsableIpv4(candidate) || candidate.all { it.isDigit() || it == '.' }) {
            return false
        }
        return resolvedAddress == gateway
    }

    /**
     * 从候选里只留已确认的网关，并归一成网关 IP 本身：主机名确认后
     * 也不拿主机名发请求，免得连接时二次解析被换到别处。纯函数。
     */
    internal fun confirmedCandidates(
        gateway: String?,
        candidates: List<String>,
        resolvedHosts: Map<String, String> = emptyMap()
    ): List<String> {
        if (gateway.isNullOrBlank()) return emptyList()
        val confirmed = candidates.any { candidate ->
            isConfirmedGatewayCandidate(candidate, gateway, resolvedHosts[candidate])
        }
        return if (confirmed) listOf(gateway) else emptyList()
    }

    /**
     * URL 是不是正好指向网关：http、同主机（严格相等，子域名/后缀
     * 冒充不算）、同端口（显式 80 与默认端口等价）、不带 userinfo。
     * 所有请求、跳转、表单 action 发出前都过这一关。纯函数。
     */
    internal fun isSameHostPort(url: String, host: String, port: Int = 80): Boolean {
        val parsed = runCatching { URL(url) }.getOrNull() ?: return false
        if (!parsed.protocol.equals("http", ignoreCase = true)) return false
        if (parsed.userInfo != null) return false
        if (!parsed.host.equals(host, ignoreCase = true)) return false
        val effectivePort = if (parsed.port == -1) parsed.defaultPort else parsed.port
        return effectivePort == port
    }

    /**
     * 表单能不能提交：action 必须同主机同端口；提交体里真带着密码
     * 字段（或调用方标了 sensitive）时只许 POST，GET 直接放弃，
     * 密码绝不拼进 URL。纯函数。
     */
    internal fun canSubmitForm(
        form: HtmlForm,
        gatewayHost: String,
        body: Map<String, String>,
        sensitive: Boolean = false
    ): Boolean {
        if (!isSameHostPort(form.action, gatewayHost)) return false
        val carriesPassword = sensitive || form.fields.any { field ->
            field.type == "password" && field.name in body
        }
        if (carriesPassword && !form.method.equals("POST", ignoreCase = true)) {
            return false
        }
        return true
    }

    /** Referer 只留 scheme/主机/端口/路径，查询串一律剥掉。纯函数。 */
    internal fun refererFor(url: String): String {
        val parsed = runCatching { URL(url) }.getOrNull() ?: return ""
        val portPart = if (parsed.port == -1) "" else ":${parsed.port}"
        val path = parsed.path.ifEmpty { "/" }
        return "${parsed.protocol}://${parsed.host}$portPart$path"
    }

    /**
     * 只探已确认的当前网关（无密码）：跟跳转找登录表单、再探已知页面。
     * 系统给不出网关就返回空，不扫别的地址。阻塞调用，放 IO 线程。
     */
    fun probe(context: Context): List<RouterProbe> {
        val results = mutableListOf<RouterProbe>()
        val deadlineNanos = System.nanoTime() + PROBE_BUDGET_NANOS
        for (address in gatewayCandidates(context)) {
            val session = Session(address, deadlineNanos)
            val home = session.get("http://$address/")
            if (home == null) {
                results.add(RouterProbe(address, reachable = false, detail = "连不上"))
                continue
            }
            results.add(
                RouterProbe(
                    address = address,
                    reachable = true,
                    detail = home.summary(),
                    isGateway = true
                )
            )
            val form = parseLoginForm(home.body, home.url)
            results.add(
                if (form != null) RouterProbe(
                    address = "登录表单",
                    reachable = true,
                    detail = "${form.method} ${form.action} · 字段 ${form.fieldNames.joinToString("/")}"
                ) else RouterProbe(
                    address = "登录表单",
                    reachable = false,
                    detail = "未找到"
                )
            )
            for (page in wlanPages.take(2)) {
                val name = page.substringAfter("nextpage=")
                val detail = session.get("http://$address$page")
                results.add(
                    RouterProbe(
                        address = name,
                        reachable = detail != null,
                        detail = detail?.summary() ?: "连不上"
                    )
                )
            }
            break // 找到网关就停，不扫别的
        }
        return results
    }

    /**
     * 一键切信道：登录（密码当场用一次）→ 打开无线设置页 → 只改信道字段
     * 提交 → 读回确认。任何一步对不上就停下说清卡在哪，不猜参数乱发。
     * 阻塞调用，放 IO 线程。channel24 / channel5 给 null 表示那频不动。
     */
    fun applyChannels(
        context: Context,
        password: String,
        channel24: Int?,
        channel5: Int?
    ): RouterApplyResult {
        if (password.isEmpty()) return RouterApplyResult(false, "先输管理密码")
        if (channel24 == null && channel5 == null) {
            return RouterApplyResult(false, "先做信道优选")
        }
        if (channel24 != null && channel24 !in 1..13) {
            return RouterApplyResult(false, "2.4GHz 信道不对")
        }
        if (channel5 != null && channel5 !in channels5) {
            return RouterApplyResult(false, "5GHz 信道不对")
        }

        val deadlineNanos = System.nanoTime() + OPERATION_BUDGET_NANOS
        for (address in gatewayCandidates(context)) {
            val (loggedIn, loginError) =
                login(address, password, "自动切", deadlineNanos)
            if (loggedIn == null) {
                // 连不上网关就放弃；连上了但登录出问题直接说清
                if (loginError == null) continue
                return RouterApplyResult(false, loginError)
            }
            val session = loggedIn.session

            for (page in wlanPages) {
                val pageUrl = "http://$address$page"
                val wlan = session.get(pageUrl) ?: continue
                for (form in parseForms(wlan.body, wlan.url)) {
                    val submission = buildChannelSubmission(form, channel24, channel5)
                        ?: continue
                    // action 跨主机/跨端口不提交（cookie 也不外发），找下一个
                    if (!canSubmitForm(form, address, submission.body)) continue
                    // 预算耗光就不发：没发出去不能报「提交无响应」
                    if (session.expired()) {
                        return RouterApplyResult(false, "响应太慢，未修改")
                    }
                    val submitted = session.submit(form, submission.body)
                        ?: return RouterApplyResult(
                            false,
                            if (session.lastRequestNotSent) {
                                "响应太慢，未修改"
                            } else {
                                "提交无响应，等 WiFi 重连"
                            }
                        )
                    // 读回同一页确认真的改了，不拿提交成功当改成功
                    val readBack = session.get(pageUrl)
                    val now = readBack?.let { currentChannels(it.body, it.url) }.orEmpty()
                    val wanted = mapOf("2.4" to channel24, "5" to channel5)
                        .filterKeys { it in submission.changedBands }
                    val confirmed = wanted.all { (band, channel) -> now[band] == channel }
                    val desc = wanted.entries.joinToString("、") { (band, channel) ->
                        "${band}GHz 信道 $channel"
                    }
                    return when {
                        confirmed -> RouterApplyResult(true, "已切到 $desc")
                        now.isEmpty() -> RouterApplyResult(
                            true, "已提交 $desc，未确认"
                        )
                        else -> RouterApplyResult(
                            false,
                            "未生效，当前 " +
                                now.entries.joinToString("、") { "${it.key}GHz 信道 ${it.value}" }
                        )
                    }
                }
            }
            return RouterApplyResult(
                false, "未找到信道选项，未提交"
            )
        }
        return RouterApplyResult(false, "连不上路由器")
    }

    /**
     * 重启路由器：登录（密码当场用一次）→ 顺着管理页链接找重启表单 →
     * 只提交写明重启的那个按钮。恢复出厂、重启无线绝不碰；
     * 找不到入口就如实说未操作，不猜地址乱发。阻塞调用，放 IO 线程。
     */
    fun reboot(context: Context, password: String): RouterApplyResult {
        if (password.isEmpty()) return RouterApplyResult(false, "先输管理密码")
        val deadlineNanos = System.nanoTime() + OPERATION_BUDGET_NANOS
        for (address in gatewayCandidates(context)) {
            val (loggedIn, loginError) =
                login(address, password, "重启", deadlineNanos)
            if (loggedIn == null) {
                if (loginError == null) continue
                return RouterApplyResult(false, loginError)
            }
            val session = loggedIn.session

            // 从登录后首页顺链接找：系统/管理类页面优先，最多看 10 页，
            // 找到就停不预取。只 GET 导航链接，注销/恢复出厂/升级绝不点。
            val visited = mutableSetOf(loggedIn.page.url)
            val queue = ArrayDeque<Pair<String, HttpResult?>>()
            queue.add(loggedIn.page.url to loggedIn.page)
            var pagesSeen = 0
            while (queue.isNotEmpty() && pagesSeen < 10) {
                val (pageUrl, fetched) = queue.removeFirst()
                val page = fetched ?: session.get(pageUrl) ?: continue
                pagesSeen++
                for (form in parseForms(page.body, page.url)) {
                    val body = buildRebootSubmission(form) ?: continue
                    // action 跨主机/跨端口的表单不提交，也不把「没发出去」
                    // 误报成已重启；继续找同主机的重启表单
                    if (!canSubmitForm(form, address, body)) continue
                    // 预算耗光就不发：没发出去绝不能报已提交重启
                    if (session.expired()) {
                        return RouterApplyResult(false, "响应太慢，未操作")
                    }
                    val submitted = session.submit(form, body)
                    if (submitted == null && session.lastRequestNotSent) {
                        return RouterApplyResult(false, "响应太慢，未操作")
                    }
                    // 重启一开始连接就断，没响应多半是已经在重启；
                    // 有响应但又回到登录页，说明会话没生效，没重启成
                    if (submitted != null && parseForms(submitted.body, submitted.url)
                            .any { f -> f.fields.any { it.type == "password" } }
                    ) {
                        return RouterApplyResult(false, "未生效，重新登录再试")
                    }
                    return RouterApplyResult(true, "已提交重启，等 WiFi 回来")
                }
                val links = parseLinks(page.body, page.url)
                    .filter { (url, text) ->
                        url !in visited && isSafeNavLink(url, text) &&
                            isSameHostPort(url, address)
                    }
                    .sortedByDescending { (url, text) -> navHintScore(url, text) }
                // 提示分高的排队首先看（深度优先）：系统页里的重启链接
                // 不会被首页一堆无关链接挤掉名额；真正抓的页数由 pagesSeen 封顶
                for ((url, _) in links.asReversed()) {
                    if (visited.size >= 60) break
                    if (visited.add(url)) queue.addFirst(url to null)
                }
            }
            return RouterApplyResult(false, "未找到重启入口，未操作")
        }
        return RouterApplyResult(false, "连不上路由器")
    }

    private class LoggedIn(val session: Session, val page: HttpResult)

    /**
     * 登录已确认的当前网关（gateway 只能来自 gatewayCandidates）。
     * 连不上返回 (null, null)；连上了但登录失败返回 (null, 原因)。
     * verb 只进文案（自动切/重启）。密码只进登录表单一次，
     * 且只许 POST 到网关同主机同端口的 action，不存盘不进文案。
     */
    private fun login(
        gateway: String,
        password: String,
        verb: String,
        deadlineNanos: Long
    ): Pair<LoggedIn?, String?> {
        if (!isUsableIpv4(gateway)) return null to null
        val session = Session(gateway, deadlineNanos)
        val home = session.get("http://$gateway/") ?: return null to null
        val loginForm = parseForms(home.body, home.url)
            .firstOrNull { form -> form.fields.any { it.type == "password" } }
            ?: return null to "未找到登录页，无法$verb"

        val loginBody = LinkedHashMap<String, String>()
        for (field in loginForm.fields) {
            if (field.name.isBlank()) continue
            when {
                field.type == "password" -> loginBody[field.name] = password
                field.type == "hidden" -> loginBody[field.name] = field.value
                field.type in setOf("text", "tel", "") &&
                    USERNAME_HINT.containsMatchIn(field.name) ->
                    // 页面预填了就用预填的；空着才按中兴常见默认 admin 填
                    loginBody[field.name] = field.value.ifBlank { "admin" }
                field.type == "submit" &&
                    loginBody.keys.none { it == field.name } ->
                    loginBody[field.name] = field.value
            }
        }
        // sensitive=true：GET 表单或跨主机 action 在 submit 里直接放弃，
        // 密码不发出；这里只报既有文案，不新增提示小字
        val afterLogin = session.submit(loginForm, loginBody, sensitive = true)
            ?: return null to "登录无响应，稍后再试"
        if (parseForms(afterLogin.body, afterLogin.url)
                .any { form -> form.fields.any { it.type == "password" } }
        ) {
            return null to "密码不对，未${if (verb == "重启") "操作" else "修改"}"
        }
        return LoggedIn(session, afterLogin) to null
    }

    private val USERNAME_HINT = Regex("user|account|name|admin", RegexOption.IGNORE_CASE)

    /** 当前页面表单里读到的信道值，按频段 "2.4"/"5" 索引。纯函数。 */
    internal fun currentChannels(html: String, baseUrl: String): Map<String, Int> {
        val result = mutableMapOf<String, Int>()
        for (form in parseForms(html, baseUrl)) {
            for (field in form.fields) {
                val band = channelBand(field) ?: continue
                field.value.toIntOrNull()?.let { result.putIfAbsent(band, it) }
            }
        }
        return result
    }

    /**
     * 把无线设置表单变成提交体：其它字段原样带回，只换信道。
     * 找不到能改的信道字段（或推荐值不在下拉选项里）返回 null，宁可不提交。
     * 纯函数，可单测。
     */
    internal fun buildChannelSubmission(
        form: HtmlForm,
        channel24: Int?,
        channel5: Int?
    ): ChannelSubmission? {
        val wanted = mapOf("2.4" to channel24, "5" to channel5)
        val body = LinkedHashMap<String, String>()
        val changed = mutableSetOf<String>()
        for (field in form.fields) {
            if (field.name.isBlank()) continue
            val band = channelBand(field)
            val target = band?.let { wanted[it] }
            when {
                band != null && target != null -> {
                    if (field.options.isNotEmpty() &&
                        target.toString() !in field.options
                    ) return null // 路由器不提供这个信道，整单放弃
                    body[field.name] = target.toString()
                    changed.add(band)
                }
                field.type == "password" -> Unit // 设置页的密码框不回传
                field.type in setOf("checkbox", "radio") -> {
                    if (field.checked) body[field.name] = field.value.ifBlank { "on" }
                }
                field.type in setOf("submit", "button", "image", "file", "reset") -> Unit
                else -> body[field.name] = field.value
            }
        }
        if (changed.isEmpty()) return null
        // 有些固件要带上提交按钮才认这单；表单里有命名的就带第一个
        form.fields.firstOrNull { it.type == "submit" && it.name.isNotBlank() }
            ?.let { body.putIfAbsent(it.name, it.value) }
        return ChannelSubmission(body, changed)
    }

    /**
     * 把重启表单变成提交体：隐藏字段和其它设置原样带回，只带写明重启的
     * 那个按钮（同表单的恢复出厂等按钮绝不带）。没有明确重启信号返回
     * null，宁可不提交。纯函数，可单测。
     */
    internal fun buildRebootSubmission(form: HtmlForm): Map<String, String>? {
        val rebootControl = form.fields.firstOrNull { isRebootControl(it) }
        // 按钮没写明、但表单本身就提交到 reboot/restart 地址，也算明确；
        // 地址带 factory/reset/wifi 的不算，怕是恢复出厂或重启无线
        val action = form.action.lowercase()
        val actionIsReboot = rebootControl == null &&
            (action.contains("reboot") || action.contains("restart")) &&
            !listOf("factory", "reset", "wifi", "wlan").any { action.contains(it) } &&
            form.fields.none { isFactoryControl(it) }
        if (rebootControl == null && !actionIsReboot) return null

        val body = LinkedHashMap<String, String>()
        for (field in form.fields) {
            if (field.name.isBlank()) continue
            when {
                field === rebootControl -> body[field.name] = field.value
                field.type == "password" -> Unit // 密码框不回传
                field.type in setOf("checkbox", "radio") -> {
                    if (field.checked) body[field.name] = field.value.ifBlank { "on" }
                }
                field.type in setOf("submit", "button", "image", "file", "reset") -> Unit
                else -> body[field.name] = field.value
            }
        }
        if (actionIsReboot) {
            form.fields.firstOrNull { it.type == "submit" && it.name.isNotBlank() }
                ?.let { body.putIfAbsent(it.name, it.value) }
        }
        return body
    }

    /** 按钮是不是写明重启整机：重启/reboot/restart，排除恢复出厂和重启无线。纯函数。 */
    internal fun isRebootControl(field: HtmlField): Boolean {
        if (field.type !in setOf("submit", "button", "image")) return false
        val text = listOf(field.name, field.id, field.value, field.label)
            .joinToString(" ").lowercase()
        if (isFactoryText(text)) return false
        if (listOf("wifi", "wlan", "无线", "ssid").any { text.contains(it) }) {
            return false
        }
        return text.contains("重启") || text.contains("reboot") ||
            text.contains("restart")
    }

    private fun isFactoryControl(field: HtmlField): Boolean =
        field.type in setOf("submit", "button", "image") &&
            isFactoryText(
                listOf(field.name, field.id, field.value, field.label)
                    .joinToString(" ").lowercase()
            )

    private fun isFactoryText(text: String): Boolean =
        listOf("出厂", "factory", "恢复默认", "default").any { text.contains(it) }

    /** 页面里的链接（地址 to 文字），相对地址已补全，脚本/锚点链接丢弃。纯函数。 */
    internal fun parseLinks(html: String, baseUrl: String): List<Pair<String, String>> =
        scanElements(html, "a").mapNotNull { element ->
            val href = parseAttrs(element.attrs)["href"]?.trim().orEmpty()
            if (href.isEmpty() || href.startsWith("#") ||
                href.startsWith("javascript:", ignoreCase = true) ||
                href.startsWith("mailto:", ignoreCase = true)
            ) {
                return@mapNotNull null
            }
            val url = runCatching { URL(URL(baseUrl), href).toString() }
                .getOrNull() ?: return@mapNotNull null
            url to stripTags(element.inner)
        }

    /**
     * 能不能顺着这个链接 GET 过去找重启表单。动作链接（注销/恢复出厂/
     * 删除/升级）绝不点；写明重启的链接只在它像页面（.lua/.asp/.html
     * 或 nextpage=）时才过去看表单，不拿 GET 当重启动作发。纯函数。
     */
    internal fun isSafeNavLink(url: String, text: String): Boolean {
        val all = (url + " " + text).lowercase()
        if (listOf(
                "logout", "注销", "退出登录", "factory", "出厂", "恢复默认",
                "delete", "删除", "upgrade", "固件升级", "reset"
            ).any { all.contains(it) }
        ) {
            return false
        }
        val rebootHint = all.contains("重启") || all.contains("reboot") ||
            all.contains("restart")
        if (rebootHint) {
            val path = url.lowercase()
            return listOf(".lua", ".asp", ".html", ".htm", "nextpage=")
                .any { path.contains(it) }
        }
        return true
    }

    /** 链接像不像系统/管理页，重启表单多半在那儿，排前面先看。纯函数。 */
    internal fun navHintScore(url: String, text: String): Int {
        val all = (url + " " + text).lowercase()
        return when {
            listOf("重启", "reboot", "restart").any { all.contains(it) } -> 3
            listOf(
                "系统", "管理", "维护", "高级", "system", "manage",
                "maintain", "advanced", "tools", "工具"
            ).any { all.contains(it) } -> 2
            listOf("设置", "setting", "config").any { all.contains(it) } -> 1
            else -> 0
        }
    }

    /**
     * 判断字段是不是信道字段、属于哪频。名字带 channel/chan 且不是带宽/模式，
     * 再按名字里的 24/5 标记、下拉选项范围、当前值依次定频段。纯函数。
     */
    internal fun channelBand(field: HtmlField): String? {
        val key = (field.name + " " + field.id).lowercase()
        if (!key.contains("channel") && !key.contains("chan")) return null
        if (listOf("width", "bandwidth", "mode", "band_width", "bw").any { key.contains(it) }) {
            return null
        }
        if (field.type in setOf("hidden", "password", "submit", "button")) return null
        return when {
            key.contains("24") || key.contains("2g") || key.contains("2.4") -> "2.4"
            key.contains("5g") || key.contains("_5") || key.contains("5_") ||
                key.endsWith("5") -> "5"
            else -> {
                val numericOptions = field.options.mapNotNull { it.toIntOrNull() }
                when {
                    numericOptions.any { it >= 36 } -> "5"
                    numericOptions.isNotEmpty() && numericOptions.all { it in 0..14 } -> "2.4"
                    (field.value.toIntOrNull() ?: 0) >= 36 -> "5"
                    (field.value.toIntOrNull() ?: 0) in 1..13 -> "2.4"
                    else -> null // 定不了频段就不碰
                }
            }
        }
    }

    /**
     * 从 HTML 里找带密码框的表单，只提取结构不留值。纯函数，可单测。
     */
    fun parseLoginForm(html: String, baseUrl: String): LoginForm? {
        val form = parseForms(html, baseUrl)
            .firstOrNull { f -> f.fields.any { it.type == "password" } } ?: return null
        return LoginForm(
            action = form.action,
            method = form.method,
            fieldNames = form.fields.map { it.name }.filter { it.isNotBlank() },
            passwordField = form.fields.first { it.type == "password" }.name,
            hiddenFieldNames = form.fields
                .filter { it.type == "hidden" }
                .map { it.name }
                .filter { it.isNotBlank() }
        )
    }

    /** 解析页面全部表单（input/select/textarea）。纯函数，可单测。 */
    internal fun parseForms(html: String, baseUrl: String): List<HtmlForm> =
        scanElements(html, "form").map { element ->
            val formAttrs = parseAttrs(element.attrs)
            val rawAction = formAttrs["action"]?.trim().orEmpty()
            val action = if (rawAction.isEmpty()) baseUrl
            else runCatching { URL(URL(baseUrl), rawAction).toString() }
                .getOrDefault(rawAction)
            HtmlForm(
                action = action,
                method = (formAttrs["method"] ?: "GET").uppercase(),
                fields = parseFields(element.inner)
            )
        }

    private fun parseFields(inner: String): List<HtmlField> {
        val fields = mutableListOf<HtmlField>()
        scanTags(inner, "input").forEach { tag ->
            val attrs = parseAttrs(tag)
            val name = attrs["name"].orEmpty()
            val type = (attrs["type"] ?: "text").lowercase()
            // 无名按钮也留着：重启按钮常没 name，只靠按钮文字认
            if (name.isBlank() && type !in setOf("submit", "button", "image")) {
                return@forEach
            }
            fields.add(
                HtmlField(
                    name = name,
                    id = attrs["id"].orEmpty(),
                    type = type,
                    value = attrs["value"].orEmpty(),
                    checked = hasWord(tag, "checked"),
                    label = if (type in setOf("submit", "button", "image")) {
                        attrs["value"].orEmpty()
                    } else ""
                )
            )
        }
        scanElements(inner, "button").forEach { element ->
            val attrs = parseAttrs(element.attrs)
            fields.add(
                HtmlField(
                    name = attrs["name"].orEmpty(),
                    id = attrs["id"].orEmpty(),
                    type = (attrs["type"] ?: "submit").lowercase(),
                    value = attrs["value"].orEmpty(),
                    label = stripTags(element.inner)
                )
            )
        }
        scanElements(inner, "select").forEach { select ->
            val attrs = parseAttrs(select.attrs)
            val name = attrs["name"].orEmpty()
            if (name.isBlank()) return@forEach
            val options = scanOptions(select.inner).map { option ->
                val optionAttrs = parseAttrs(option.attrs)
                val value = optionAttrs["value"] ?: option.inner.trim()
                value to hasWord(option.attrs, "selected")
            }
            fields.add(
                HtmlField(
                    name = name,
                    id = attrs["id"].orEmpty(),
                    type = "select",
                    value = options.firstOrNull { it.second }?.first
                        ?: options.firstOrNull()?.first.orEmpty(),
                    options = options.map { it.first }
                )
            )
        }
        scanElements(inner, "textarea").forEach { element ->
            val attrs = parseAttrs(element.attrs)
            val name = attrs["name"].orEmpty()
            if (name.isBlank()) return@forEach
            fields.add(
                HtmlField(
                    name = name,
                    id = attrs["id"].orEmpty(),
                    type = "textarea",
                    value = element.inner.trim()
                )
            )
        }
        return fields
    }

    /**
     * 线性扫属性：名字 [\w][\w-]*、等号两侧可有空白、值双引号/单引号/
     * 裸值（到空白或 > 为止），同名后者赢。原正则在超长无等号 token 上
     * 逐位回溯（4 万字符约 16 秒），这里每字符只过一遍。纯函数。
     */
    private fun parseAttrs(text: String): Map<String, String> {
        val attrs = LinkedHashMap<String, String>()
        var i = 0
        while (i < text.length) {
            if (!isWordChar(text[i])) {
                i++
                continue
            }
            val nameStart = i
            i++
            while (i < text.length && (isWordChar(text[i]) || text[i] == '-')) i++
            val name = text.substring(nameStart, i).lowercase()
            var j = i
            while (j < text.length && text[j].isHtmlSpace()) j++
            if (j >= text.length || text[j] != '=') continue
            j++
            while (j < text.length && text[j].isHtmlSpace()) j++
            if (j >= text.length) break
            val quote = text[j]
            if (quote == '"' || quote == '\'') {
                val valueStart = j + 1
                var k = valueStart
                while (k < text.length && text[k] != quote) k++
                if (k >= text.length) break // 引号没闭合，后面不再认
                attrs[name] = text.substring(valueStart, k)
                i = k + 1
            } else {
                val valueStart = j
                var k = j
                while (k < text.length && !text[k].isHtmlSpace() && text[k] != '>') k++
                if (k == valueStart) {
                    i = j + 1 // 等号后直接是 >，跳过这个字符防原地打转
                    continue
                }
                attrs[name] = text.substring(valueStart, k)
                i = k
            }
        }
        return attrs
    }

    /** 一个已闭合元素：开标签属性原文 + 内层原文。 */
    private class HtmlElement(val attrs: String, val inner: String)

    /**
     * 线性扫全部已闭合的 <tag ...>...</tag>：内层取到第一个闭合标签
     * （与原非贪婪正则同口径），没闭合的开标签后面再无闭合就整段停，
     * 不逐个开标签重扫到尾（256KB 未闭合 form 原约 64 秒）。纯函数。
     */
    private fun scanElements(html: String, tag: String): List<HtmlElement> {
        val elements = mutableListOf<HtmlElement>()
        var from = 0
        while (true) {
            val open = findOpenTag(html, tag, from) ?: break
            val close = findCloseTag(html, tag, open.contentStart) ?: break
            elements.add(
                HtmlElement(open.attrs, html.substring(open.contentStart, close.first))
            )
            from = close.second
        }
        return elements
    }

    /** 线性扫全部 <tag ...> 开标签，返回各自属性原文。纯函数。 */
    private fun scanTags(html: String, tag: String): List<String> {
        val tags = mutableListOf<String>()
        var from = 0
        while (true) {
            val open = findOpenTag(html, tag, from) ?: break
            tags.add(open.attrs)
            from = open.contentStart
        }
        return tags
    }

    /** option 常不写闭合：内层取到下一个 < 为止，与原正则同口径。 */
    private fun scanOptions(html: String): List<HtmlElement> {
        val options = mutableListOf<HtmlElement>()
        var from = 0
        while (true) {
            val open = findOpenTag(html, "option", from) ?: break
            var end = open.contentStart
            while (end < html.length && html[end] != '<') end++
            options.add(
                HtmlElement(open.attrs, html.substring(open.contentStart, end))
            )
            from = end
        }
        return options
    }

    private class OpenTag(val attrs: String, val contentStart: Int)

    /**
     * 从 [from] 起找下一个 <tag ...>：标签名后须是词边界（与原 \b
     * 同口径），属性区认引号、引号里的 > 不算标签结束；引号始终
     * 没闭合时退回引号内第一个 >（原 [^>]* 的口径），不整页放弃。
     * 每字符至多被扫一遍：候选开标签的属性区扫完即越过。纯函数。
     */
    private fun findOpenTag(html: String, tag: String, from: Int): OpenTag? {
        var i = from
        while (i < html.length) {
            val lt = html.indexOf('<', i)
            if (lt < 0) return null
            val nameStart = lt + 1
            if (!html.regionMatches(nameStart, tag, 0, tag.length, ignoreCase = true)) {
                i = lt + 1
                continue
            }
            val afterName = nameStart + tag.length
            if (afterName < html.length && isWordChar(html[afterName])) {
                i = lt + 1
                continue
            }
            var j = afterName
            var quote: Char? = null
            var firstQuotedGt = -1
            while (j < html.length) {
                val c = html[j]
                when {
                    quote != null -> {
                        if (c == quote) quote = null
                        else if (c == '>' && firstQuotedGt < 0) firstQuotedGt = j
                    }
                    c == '"' || c == '\'' -> quote = c
                    c == '>' -> return OpenTag(
                        html.substring(afterName, j), j + 1
                    )
                }
                j++
            }
            // 到尾都没等到标签结束：引号里藏过 > 就按那个收尾，否则没了
            return if (firstQuotedGt >= 0) {
                OpenTag(html.substring(afterName, firstQuotedGt), firstQuotedGt + 1)
            } else {
                null
            }
        }
        return null
    }

    /** 找 </tag>，返回闭合标签的起止（止为 > 之后）。纯函数。 */
    private fun findCloseTag(html: String, tag: String, from: Int): Pair<Int, Int>? {
        var i = from
        while (i < html.length) {
            val lt = html.indexOf('<', i)
            if (lt < 0) return null
            val nameStart = lt + 1
            if (nameStart < html.length && html[nameStart] == '/' &&
                html.regionMatches(nameStart + 1, tag, 0, tag.length, ignoreCase = true)
            ) {
                val afterName = nameStart + 1 + tag.length
                if (afterName < html.length && html[afterName] == '>') {
                    return lt to afterName + 1
                }
            }
            i = lt + 1
        }
        return null
    }

    /** 去标签、空白折成单个空格、去首尾。没闭合的 < 原样留着。纯函数。 */
    private fun stripTags(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var pendingSpace = false
        fun emit(c: Char) {
            if (c.isHtmlSpace()) {
                pendingSpace = out.isNotEmpty()
            } else {
                if (pendingSpace) out.append(' ')
                pendingSpace = false
                out.append(c)
            }
        }
        while (i < text.length) {
            if (text[i] == '<') {
                val gt = text.indexOf('>', i + 1)
                if (gt < 0) {
                    while (i < text.length) emit(text[i++])
                    break
                }
                emit(' ')
                i = gt + 1
            } else {
                emit(text[i])
                i++
            }
        }
        return out.toString()
    }

    /** 属性原文里有没有独立的词（词边界口径与原 \bchecked\b 一致）。 */
    private fun hasWord(text: String, word: String): Boolean {
        var i = 0
        while (i + word.length <= text.length) {
            if (text.regionMatches(i, word, 0, word.length, ignoreCase = true) &&
                (i == 0 || !isWordChar(text[i - 1])) &&
                (i + word.length == text.length ||
                    !isWordChar(text[i + word.length]))
            ) {
                return true
            }
            i++
        }
        return false
    }

    /** 页面标题（1~60 字、纯文本），找不到回空。线性扫，纯函数。 */
    private fun pageTitle(html: String): String {
        var from = 0
        while (true) {
            val open = findOpenTag(html, "title", from) ?: return ""
            var end = open.contentStart
            while (end < html.length && html[end] != '<') end++
            val length = end - open.contentStart
            if (length in 1..60 &&
                html.regionMatches(end, "</title>", 0, 8, ignoreCase = true)
            ) {
                return html.substring(open.contentStart, end).trim()
            }
            from = open.contentStart
        }
    }

    private fun isWordChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    private fun Char.isHtmlSpace(): Boolean =
        this == ' ' || this == '\t' || this == '\n' ||
            this == '\u000B' || this == '\u000C' || this == '\r'

    /** 表单编码。纯函数。 */
    internal fun encodeFormBody(body: Map<String, String>): String =
        body.entries.joinToString("&") { (name, value) ->
            URLEncoder.encode(name, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
        }

    /** 从 Set-Cookie 头取 name=value。纯函数。名字/值异常长的不认。 */
    internal fun parseSetCookie(header: String): Pair<String, String>? {
        val first = header.substringBefore(';').trim()
        val eq = first.indexOf('=')
        if (eq <= 0) return null
        val name = first.substring(0, eq).trim()
        val value = first.substring(eq + 1).trim()
        if (name.isEmpty() || name.length > 128 || value.length > 4096) return null
        return name to value
    }

    /** 会话 cookie 有界：新名字超上限淘汰最旧的，同名更新不淘汰。 */
    internal fun putBoundedCookie(
        cookies: LinkedHashMap<String, String>,
        name: String,
        value: String,
        maxCookies: Int = 32
    ) {
        if (name !in cookies) {
            while (cookies.size >= maxCookies && cookies.isNotEmpty()) {
                cookies.remove(cookies.keys.first())
            }
        }
        cookies[name] = value
    }

    private data class HttpResult(
        val code: Int,
        val body: String,
        val url: String,
        val location: String = ""
    ) {
        fun summary(): String {
            val title = pageTitle(body)
            return if (title.isNotEmpty()) "$code · $title" else "$code"
        }
    }

    /**
     * 一次性会话，绑死已确认的网关：手动跟跳转、内存 cookie、带 Referer。
     * 每个请求、每次跳转、每个表单 action 都必须与网关同主机同端口，
     * 跨主机/跨端口一律放弃（密码和 cookie 都不外发）；含密码的表单
     * 只许 POST。Referer 剥掉查询串，绝不带含密码/令牌的 URL。
     * 整次操作共用 [deadlineNanos]：过期不再发新请求，正在
     * 滴水慢发的连接由看门狗到点断开，不让界面无限等。
     */
    private class Session(
        private val gatewayHost: String,
        private val deadlineNanos: Long
    ) {
        private val cookies = LinkedHashMap<String, String>()
        private var lastUrl: String = ""

        /**
         * 上一次请求一跳都没发出去（预算已耗光/表单不许提交）。
         * 调用方据此区分「没发」和「发了没响应」，前者绝不能
         * 报成已提交重启/已提交修改。
         */
        var lastRequestNotSent: Boolean = false
            private set

        fun expired(): Boolean = System.nanoTime() >= deadlineNanos

        fun get(url: String): HttpResult? =
            if (isSameHostPort(url, gatewayHost)) request("GET", url, null) else null

        fun submit(
            form: HtmlForm,
            body: Map<String, String>,
            sensitive: Boolean = false
        ): HttpResult? {
            if (!canSubmitForm(form, gatewayHost, body, sensitive)) {
                lastRequestNotSent = true
                return null
            }
            return if (form.method.equals("POST", ignoreCase = true)) {
                request("POST", form.action, encodeFormBody(body))
            } else {
                // 走到这里的 GET 表单提交体里没有密码（canSubmitForm 已挡）
                val separator = if (form.action.contains('?')) "&" else "?"
                request("GET", form.action + separator + encodeFormBody(body), null)
            }
        }

        private fun request(method: String, url: String, body: String?): HttpResult? {
            var currentMethod = method
            var currentUrl = url
            var currentBody = body
            lastRequestNotSent = false
            var lastResult: HttpResult? = null
            repeat(6) {
                if (!isSameHostPort(currentUrl, gatewayHost)) return null
                if (expired()) {
                    // 一跳都没发就如实标记；已发过（在跟跳转）就停在
                    // 上一跳响应，提交动作已经发生，不能说没发
                    if (lastResult == null) lastRequestNotSent = true
                    return lastResult
                }
                val result = rawRequest(currentMethod, currentUrl, currentBody)
                    ?: return null
                lastResult = result
                if (result.code !in setOf(301, 302, 303, 307, 308)) return result
                val location = result.location.ifBlank { return result }
                val next = runCatching { URL(URL(currentUrl), location) }.getOrNull()
                    ?: return result
                // 跳转跨主机/跨端口/换 scheme 就停在当前响应，不跟过去，
                // 307/308 保留的 POST 体（含密码）也不会被带出网关
                if (!isSameHostPort(next.toString(), gatewayHost)) return result
                if (result.code != 307 && result.code != 308) {
                    currentMethod = "GET"
                    currentBody = null
                }
                currentUrl = next.toString()
            }
            return null
        }

        private fun rawRequest(method: String, url: String, body: String?): HttpResult? {
            if (!isSameHostPort(url, gatewayHost)) return null
            val target = RouterHttp.requestTarget(url) ?: return null
            val headers = mutableListOf("User-Agent" to "AnyFREE-WLAN")
            val referer = refererFor(lastUrl)
            if (referer.isNotBlank()) headers += "Referer" to referer
            if (cookies.isNotEmpty()) {
                headers += "Cookie" to
                    cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            }
            if (body != null) {
                headers += "Content-Type" to "application/x-www-form-urlencoded"
            }
            // 裸 socket 直连已确认的网关 IP：HttpURLConnection 受
            // 明文放行表管辖，网段改过的网关不在表里会被系统拦成
            // 连不上（见 RouterHttp）。跳转不自动跟、cookie 手动带，
            // 与原先口径一致；截止时刻与看门狗在 RouterHttp 里。
            val result = RouterHttp.execute(
                host = gatewayHost,
                port = 80,
                method = method,
                target = target,
                headers = headers,
                body = body?.toByteArray(Charsets.UTF_8),
                deadlineNanos = deadlineNanos
            ) ?: return null
            result.setCookies.forEach { header ->
                parseSetCookie(header)?.let { (name, value) ->
                    putBoundedCookie(cookies, name, value)
                }
            }
            lastUrl = url
            return HttpResult(result.code, result.body, url, result.location)
        }
    }
}
