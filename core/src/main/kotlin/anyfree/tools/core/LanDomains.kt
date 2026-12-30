package anyfree.tools.core

/**
 * 内网域名判定（纯 Kotlin，Win11 桌面端可直接复用）。
 *
 * nas.lan、router.local、单标签主机名、私网反向解析这类名字只有
 * 当前网络自己的 DNS（路由器）答得出来。以前直连模式把它们送去
 * 223.5.5.5、全开送去远程 DNS：解析不了，还把内网设备名泄漏给
 * 公共/远程解析方。规矩：内网名只问当前网络的 DNS，问不到就
 * 本地失败，绝不退回公共 DNS。
 *
 * 后缀清单只收没有公网委派、约定俗成给内网用的：
 * local（mDNS 保留）、lan/home/corp/intranet/localdomain（路由器
 * 与企业网常用）、internal（ICANN 2024 年保留给私有用途）、
 * home.arpa（RFC 8375 家庭网络专用）。不收 DHCP 搜索域：
 * 运营商下发的搜索域可能是公网后缀，照单全收等于把一整片
 * 公网域名改道直连，代价比漏一个内网名大。
 */
object LanDomains {

    val suffixes = listOf(
        "local", "lan", "home", "corp", "intranet", "internal",
        "localdomain", "home.arpa"
    )

    /**
     * 私网反向解析区：10/8、172.16/12、192.168/16、169.254/16 的
     * in-addr.arpa，以及 ULA（fc00::/7）的 ip6.arpa。公网 IP 的
     * 反向解析不在内，照常走原来的分流，不把 PTR 全改道。
     */
    val reverseSuffixes: List<String> = buildList {
        add("10.in-addr.arpa")
        add("168.192.in-addr.arpa")
        add("254.169.in-addr.arpa")
        for (second in 16..31) add("$second.172.in-addr.arpa")
        // fc00::/7 反向：首字节 fc/fd，逆序 nibble 是 c.f / d.f
        add("c.f.ip6.arpa")
        add("d.f.ip6.arpa")
    }

    /** sing-box domain_suffix 用的全清单（正向 + 私网反向）。 */
    val allSuffixes: List<String> = suffixes + reverseSuffixes

    /**
     * 是不是内网名：已知内网后缀、私网反向区，或单标签主机名
     * （nas、router 这类没点的名字，公网 DNS 本来就答不了）。
     * 大小写和尾点不敏感；空串和纯点不算。
     */
    // 带点后缀预先拼好：每条 DNS 查询都判一遍，原先逐条现拼
    // ".$suffix" 字符串，二十几条就是二十几次小分配
    private val dottedSuffixes: List<String> = allSuffixes.map { ".$it" }

    fun isLanHost(host: String): Boolean {
        val name = normalizeHostName(host)
        if (name.isEmpty()) return false
        if (!name.contains('.')) return true
        return allSuffixes.indices.any {
            name == allSuffixes[it] || name.endsWith(dottedSuffixes[it])
        }
    }

    /**
     * 当前网络的 DNS 能不能拿来问内网名。只认 IP 字面量；
     * 排除自己两条通道宣告的地址（问过去就是问自己，死循环）、
     * 回环、未指定、组播、链路本地（带 zone 才通，sing-box 的
     * server 字段带不了，家里几乎都有 IPv4 路由器 DNS 顶着）。
     * DHCP 下发的公网 DNS 允许：那是用户这张网自己选的解析方，
     * 与不开优化时的去向一致，不比原来更漏。
     */
    fun usableLanDns(address: String): Boolean {
        val value = address.trim().lowercase().substringBefore('%')
        if (value.isEmpty() || value != address.trim().lowercase()) return false
        if (value in CHANNEL_DNS) return false
        return if (':' in value) usableIpv6(value) else usableIpv4(value)
    }

    private val CHANNEL_DNS = setOf(
        "10.8.0.1", "fdfe:dcba:9876::1", "172.19.0.1"
    )

    private fun usableIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            if (part.isEmpty() || part.any { !it.isDigit() }) return false
            if (part.length > 1 && part[0] == '0') return false
            part.toIntOrNull() ?: return false
        }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        // 0/8 未指定、127/8 回环、224+ 组播与保留，都不是 DNS
        return a != 0 && a != 127 && a < 224
    }

    private fun usableIpv6(value: String): Boolean {
        if (value == "::" || value == "::1") return false
        // 只认十六进制、冒号和内嵌 IPv4 的点，其余是坏输入
        if (value.any { it !in "0123456789abcdef:." }) return false
        val first = value.substringBefore(':')
        if (first.isEmpty()) return true // :: 开头的公网压缩地址
        val head = first.toIntOrNull(16) ?: return false
        // fe80::/10 链路本地、ff00::/8 组播
        if (head in 0xFE80..0xFEBF) return false
        if (head >= 0xFF00) return false
        return true
    }

    /** 从候选里挑能用的，保序去重，最多 [limit] 个。 */
    fun pickLanDns(candidates: List<String>, limit: Int = 3): List<String> =
        candidates.map { it.trim() }
            .filter { usableLanDns(it) }
            .distinct()
            .take(limit)
}
