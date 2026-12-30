package anyfree.tools.wlan

import anyfree.tools.core.LanDomains

enum class CaptureResult(val label: String, val problem: Boolean = false) {
    BLOCKED("已拦截"),
    WAITING("等待回复"),
    REPLIED("已收到回复"),
    NO_REPLY("结束时未见回复", true),
    RESOLVED("域名已解析"),
    DNS_ANSWER("DNS 已应答"),
    DNS_EMPTY("无此类记录"),
    DNS_MISSING("域名不存在", true),
    DNS_REFUSED("DNS 拒绝查询", true),
    DNS_ERROR("DNS 解析出错", true),
    DNS_TIMEOUT("DNS 没有回复", true),
    NO_LAN_DNS("没有内网 DNS", true),
    PREFER_ADDRESS("改查 IP 地址"),
    PREFER_IPV4("优先使用 IPv4")
}

internal data class DomainRecord(val latest: CaptureEntry, val count: Int)

internal fun domainRecords(entries: List<CaptureEntry>): List<DomainRecord> {
    val latest = LinkedHashMap<String, DomainRecord>()
    for (entry in entries) {
        val host = entry.host.lowercase().trimEnd('.')
        val current = latest[host]
        latest[host] = if (current == null) DomainRecord(entry, 1) else current.copy(count = current.count + 1)
    }
    return latest.values.toList()
}

internal fun dnsCaptureResult(response: ByteArray?, hasAddress: Boolean): CaptureResult {
    if (response == null) return CaptureResult.DNS_TIMEOUT
    if (response.size < 12 || response[2].toInt() and 0x82 != 0x80) return CaptureResult.DNS_ERROR
    return when (response[3].toInt() and 0x0f) {
        0 -> when {
            hasAddress -> CaptureResult.RESOLVED
            response[6].toInt() == 0 && response[7].toInt() == 0 -> CaptureResult.DNS_EMPTY
            else -> CaptureResult.DNS_ANSWER
        }
        3 -> CaptureResult.DNS_MISSING
        5 -> CaptureResult.DNS_REFUSED
        else -> CaptureResult.DNS_ERROR
    }
}

internal fun splitRouteReason(action: String, host: String, rule: String): String {
    val match = rule.lowercase()
    return when (action) {
        "已拦截" -> if ("geosite-ads" in match || "adblock-big" in match) "命中广告规则" else "命中拦截规则"
        "VPN" -> when {
            "domain_regex=" in match -> "不在内地直连名单"
            match == "final" -> "默认出口"
            else -> ""
        }
        else -> when {
            "ip_is_private" in match -> "局域网或本机地址"
            "package_name" in match -> "此应用指定直连"
            "geosite-cn" in match -> "命中内地域名库"
            "geoip-cn" in match -> "命中内地 IP 库"
            "domain_" in match && LanDomains.isLanHost(host) -> "局域网设备名"
            "domain_suffix=" in match -> "已开启站点直连例外"
            else -> ""
        }
    }
}
