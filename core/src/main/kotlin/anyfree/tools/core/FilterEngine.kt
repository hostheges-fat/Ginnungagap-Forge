package anyfree.tools.core

/**
 * 域名规范化：trim+去尾点+小写。DNS 来的名字本就小写无尾点，
 * 热路径每条查询要规范化好几遍（直连名单/内网名单/拦截表/
 * 用户规则/缓存键）：已规范的纯 ASCII 名原样返回不分配，
 * 其余走完整规范化，语义不变。
 */
fun normalizeHostName(s: String): String {
    if (s.isNotEmpty() && s.first() > ' ' && s.last() > ' ' &&
        s.last() != '.' &&
        s.all { it.code < 128 && it !in 'A'..'Z' }
    ) return s
    return s.trim().trimEnd('.').lowercase()
}

/**
 * 排序域名表二分后缀匹配。66 万条也快，安卓/桌面共用。
 * 常驻形态是一整块字节 + 偏移表，不是一条一个 String：66 万个 String
 * 在后台进程里常驻约 40MB，字节块约 16MB，通道进程更不容易被系统清掉。
 */
class DomainIndex private constructor(
    private val blob: ByteArray,
    private val offsets: IntArray, // size+1 个，第 i 条是 blob[offsets[i] until offsets[i+1]]
) {
    constructor(domains: Collection<String>) : this(pack(domains))

    private constructor(packed: Pair<ByteArray, IntArray>) : this(packed.first, packed.second)

    val size: Int get() = offsets.size - 1

    fun contains(host: String): Boolean = longestMatch(host) > 0

    /** 只认整条相等，不认子域。算规则条数去重用。 */
    fun containsExact(host: String): Boolean =
        indexOf(normalize(host).toByteArray(Charsets.UTF_8)) >= 0

    /**
     * 命中的最长后缀长度，0=未命中。拦截/放行冲突时更具体的赢。
     * 这是直连 DNS 每条查询都要走的热路径（大表+cn 表+例外表各查
     * 一遍）：原先逐级后缀各截一个新字符串、各编码一份字节数组，
     * 一条查询十几次小分配。现整名只编码一次，后缀直接拿同一份
     * 字节的切片二分，不再逐级分配。DNS 名是 punycode 纯 ASCII，
     * 字符偏移即字节偏移；混入非 ASCII 时退回逐级编码的旧路，
     * 返回的仍是字符长度，语义不变。
     */
    fun longestMatch(host: String): Int {
        val cur = normalize(host)
        val lastDot = cur.lastIndexOf('.')
        if (lastDot < 0) return 0
        if (cur.all { it.code < 128 }) {
            val bytes = cur.toByteArray(Charsets.UTF_8)
            var start = 0
            // 后缀必须还含点才查（单标签不查，与原逐级截断一致）
            while (start < lastDot) {
                if (indexOf(bytes, start, bytes.size - start) >= 0) {
                    return cur.length - start
                }
                start = cur.indexOf('.', start) + 1
            }
            return 0
        }
        var rest = cur
        while (rest.contains('.')) {
            if (indexOf(rest.toByteArray(Charsets.UTF_8)) >= 0) return rest.length
            rest = rest.substring(rest.indexOf('.') + 1)
        }
        return 0
    }

    private fun indexOf(
        target: ByteArray,
        targetOffset: Int = 0,
        targetLength: Int = target.size
    ): Int {
        var lo = 0
        var hi = size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = compareEntry(mid, target, targetOffset, targetLength)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun compareEntry(
        i: Int,
        target: ByteArray,
        targetOffset: Int,
        targetLength: Int
    ): Int {
        val start = offsets[i]
        val len = offsets[i + 1] - start
        val n = minOf(len, targetLength)
        for (k in 0 until n) {
            val a = blob[start + k].toInt() and 0xFF
            val b = target[targetOffset + k].toInt() and 0xFF
            if (a != b) return a - b
        }
        return len - targetLength
    }

    companion object {
        private fun normalize(s: String): String = normalizeHostName(s)

        private fun pack(domains: Collection<String>): Pair<ByteArray, IntArray> {
            val sorted = domains.map(::normalize).filter { it.isNotEmpty() }
                .distinct().sorted()
            val blob = ByteArray(sorted.sumOf { it.toByteArray(Charsets.UTF_8).size })
            val offsets = IntArray(sorted.size + 1)
            var pos = 0
            sorted.forEachIndexed { i, d ->
                offsets[i] = pos
                val bytes = d.toByteArray(Charsets.UTF_8)
                bytes.copyInto(blob, pos)
                pos += bytes.size
            }
            offsets[sorted.size] = pos
            return blob to offsets
        }

        /**
         * 从逐行读入的域名建表：文件本身已排序时直接打包，
         * 不生成 66 万个 String 也不重排。发现乱序就退回收集排序，
         * 绝不拿乱序表做二分（会静默漏拦）。
         */
        fun fromLines(lines: Sequence<String>): DomainIndex {
            var blob = ByteArray(1 shl 20)
            var offsets = IntArray(1024)
            var count = 0
            var pos = 0
            var prev: ByteArray? = null
            val iterator = lines.iterator()
            while (iterator.hasNext()) {
                val d = normalize(iterator.next())
                if (d.isEmpty()) continue
                val bytes = d.toByteArray(Charsets.UTF_8)
                val p = prev
                if (p != null) {
                    val cmp = compareBytes(p, bytes)
                    if (cmp == 0) continue
                    if (cmp > 0) {
                        // 乱序：把已打包的解出来，连同剩下的走收集排序
                        val all = ArrayList<String>(count + 1024)
                        for (i in 0 until count) {
                            // 最后一条的结束偏移还没写（打包完才写），用 pos
                            val end = if (i + 1 < count) offsets[i + 1] else pos
                            all.add(String(blob, offsets[i], end - offsets[i],
                                Charsets.UTF_8))
                        }
                        all.add(d)
                        while (iterator.hasNext()) all.add(iterator.next())
                        return DomainIndex(all)
                    }
                }
                if (pos + bytes.size > blob.size) {
                    blob = blob.copyOf(maxOf(blob.size * 2, pos + bytes.size))
                }
                if (count + 1 >= offsets.size) offsets = offsets.copyOf(offsets.size * 2)
                offsets[count] = pos
                bytes.copyInto(blob, pos)
                pos += bytes.size
                count++
                prev = bytes
            }
            offsets[count] = pos
            return DomainIndex(blob.copyOf(pos), offsets.copyOf(count + 1))
        }

        private fun compareBytes(a: ByteArray, b: ByteArray): Int {
            val n = minOf(a.size, b.size)
            for (k in 0 until n) {
                val x = a[k].toInt() and 0xFF
                val y = b[k].toInt() and 0xFF
                if (x != y) return x - y
            }
            return a.size - b.size
        }
    }
}

enum class Decision { BLOCK, ALLOW, TUNNEL_ONLY }

data class FilterResult(val decision: Decision, val rule: String?, val reason: String)

/**
 * AdGuard 语法子集：||域名^、||域名/路径、@@例外、$important。
 * 只做网络规则，不做元素隐藏（那需要改页面，App 内无意义）。
 */
class FilterEngine(ruleLines: List<String>) {
    data class Rule(val raw: String, val exception: Boolean, val important: Boolean,
                    val host: String, val pathPrefix: String?)
    val rules: List<Rule> = ruleLines.mapNotNull { parse(it) }
    val ruleCount: Int get() = rules.size

    fun decide(host: String, path: String = "/"): FilterResult {
        val h = host.trim().trimEnd('.').lowercase()
        // 更具体的规则赢：路径规则 > 整域规则，长域名 > 父域名；
        // $important 只在具体程度相同时压过对方。
        // 例：@@images.pinduoduo.com 放行商品图，但 /marketing_api 路径仍拦；
        // @@amap.com 放行地图，但 optimus-ads.amap.com 仍拦。
        fun score(r: Rule) = r.host.length + (r.pathPrefix?.length ?: 0) * 2
        var best: Rule? = null
        for (r in rules) {
            if (!hostMatches(r.host, h)) continue
            if (r.pathPrefix != null && !path.startsWith(r.pathPrefix)) continue
            val b = best
            if (b == null || score(r) > score(b) ||
                (score(r) == score(b) && r.important && !b.important)) best = r
        }
        // 固定/支付域名先过拦截规则再盲隧道：collect.alipay.com 这类广告子域
        // 在 CONNECT 阶段就能断掉，不用解密；没命中拦截才 TUNNEL_ONLY，
        // 例外规则（mapi.alipay.com）也只到盲隧道为止，永不解密。
        val r = best
        if (r != null && !r.exception)
            return FilterResult(Decision.BLOCK, r.raw, "广告/追踪规则")
        if (PinningRegistry.isPinnedHost(h))
            return FilterResult(Decision.TUNNEL_ONLY, r?.raw, "证书固定，不解密")
        return if (r != null) FilterResult(Decision.ALLOW, r.raw, "例外规则")
        else FilterResult(Decision.ALLOW, null, "未命中")
    }
    private fun hostMatches(ruleHost: String, host: String) =
        host == ruleHost || host.endsWith(".$ruleHost")
    companion object {
        fun parse(line: String): Rule? {
            var s = line.trim()
            if (s.isEmpty() || s.startsWith("!") || s.startsWith("#") || s.startsWith("[")) return null
            val exception = s.startsWith("@@"); if (exception) s = s.removePrefix("@@")
            if (!s.startsWith("||")) return null
            s = s.removePrefix("||")
            val important = s.contains("\$important")
            s = s.substringBefore('$').removeSuffix("^")
            val slash = s.indexOf('/')
            val host = if (slash < 0) s else s.substring(0, slash)
            val path = if (slash < 0) null else s.substring(slash).removeSuffix("*")
            if (host.isEmpty() || !host.contains('.')) return null
            return Rule(line.trim(), exception, important, host.lowercase(), path)
        }
    }
}

/**
 * 证书固定 / 不信任用户 CA 的主流 App 与域名：HTTPS 解密对它们无效，
 * 硬解只会断网。策略：不解密（盲隧道），靠 DNS 域名拦截 + 路径规则对
 * 浏览器/未固定 App 生效。界面必须如实标注，不能装能拦。
 */
object PinningRegistry {
    val pinnedApps = mapOf(
        "com.eg.android.AlipayGphone" to "支付宝",
        "com.taobao.taobao" to "淘宝",
        "com.tmall.wireless" to "天猫",
        "com.tencent.mm" to "微信",
        "com.tencent.mobileqq" to "QQ",
        "com.jingdong.app.mall" to "京东",
        "com.ss.android.ugc.aweme" to "抖音",
        "com.sina.weibo" to "微博",
        "tv.danmaku.bili" to "哔哩哔哩",
        "com.xingin.xhs" to "小红书",
        "com.xunmeng.pinduoduo" to "拼多多",
        "com.coolapk.market" to "酷安",
        "cn.com.yunma.school.app" to "易校园",
        "com.autonavi.minimap" to "高德地图",
        "com.baidu.BaiduMap" to "百度地图",
        "com.tencent.map" to "腾讯地图",
        "com.smile.gifmaker" to "快手",
        "com.twitter.android" to "X",
    )
    // 支付/登录核心域名永不解密，防断支付
    private val neverDecrypt = DomainIndex(listOf(
        "alipay.com", "alipayobjects.com", "tenpay.com", "wechatpay.cn",
        "unionpay.com", "95516.com", "icbc.com.cn", "ccb.com", "abchina.com",
        "boc.cn", "bankcomm.com", "cmbchina.com", "psbc.com",
    ))
    fun isPinnedHost(host: String): Boolean = neverDecrypt.contains(host)
    fun labelForPackage(pkg: String): String? = pinnedApps[pkg]
}
