package anyfree.tools.core

/**
 * sing-box 配置生成器（纯 Kotlin，零平台依赖，Win11 桌面端可直接复用）。
 *
 * 目标架构：一个 TUN 通道同时做三件事——
 *  1. 内地直连（geosite-cn / geoip-cn 走 direct）
 *  2. 国际走 WireGuard endpoint（final 出站）
 *  3. 全地域广告拦截（geosite-category-ads-all + 本地内地平台域名，DNS 层 reject + 路由层 block）
 *
 * 私钥只作为参数进内存拼 JSON，调用方负责不落日志、不进 UI。
 * 生成的 JSON 里含私钥，只能写进应用私有目录，绝不能进仓库。
 */
data class WgPeerParams(
    val address: String,          // 服务器域名或 IP
    val port: Int,
    val publicKey: String,
    val preSharedKey: String = "",
    val allowedIps: List<String> = listOf("0.0.0.0/0", "::/0"),
    val persistentKeepalive: Int = 25
)

data class WgParams(
    val privateKey: String,
    val addresses: List<String>,  // 如 10.2.0.2/32
    val dns: List<String> = emptyList(),
    val mtu: Int = 1280,
    val peers: List<WgPeerParams>
)

data class OpenVpnServer(
    val host: String,
    val port: Int,
    val network: String // udp / tcp
)

/**
 * OpenVPN .ovpn 解析结果（含私钥/密码，只在内存里用，不进 UI/日志）。
 * 只支持 TLS 模式 + 内联证书：sing-box 1.14+ openvpn-client endpoint。
 * 外部证书文件、tap、静态密钥、scramble 不支持，解析时如实报错。
 */
data class OpenVpnParams(
    val servers: List<OpenVpnServer>,
    val remoteRandom: Boolean = false,
    val username: String = "",
    val password: String = "",
    val ca: String,
    val clientCert: String = "",
    val clientKey: String = "",
    val controlWrapType: String = "", // tls_auth / tls_crypt / tls_crypt_v2
    val controlWrapKey: String = "",
    val controlWrapDirection: String = "", // client / server，仅 tls_auth
    val serverName: String = "",
    val serverNameType: String = "",
    val remoteCertTls: String = "", // server / client / none
    val tlsVersionMin: String = "",
    val tlsCipher: String = "",
    val dataCiphers: List<String> = emptyList(),
    val dataCiphersFallback: String = "",
    val auth: String = "",
    val mssFix: Int = 0,
    val mtu: Int = 0,
    val compression: String = "",
    val compressionLzo: String = "",
    val pingIntervalSec: Int = 0,
    val pingRestartSec: Int = 0,
    val pingRestartDisabled: Boolean = false,
    val renegotiateSec: Int = 0,
    val renegotiateDisabled: Boolean = false,
    val explicitExitNotify: Int = 0
)

sealed interface OpenVpnParse {
    data class Ok(val params: OpenVpnParams) : OpenVpnParse
    data class Err(val reason: String) : OpenVpnParse
}

data class SingBoxOptions(
    /** 广告拦截总开关。关掉则不下发任何拦截规则。 */
    val adBlock: Boolean = true,
    /** 本地内地平台广告域名（cn-platform-rules 提取的整域规则），内联进配置。 */
    val localAdDomains: List<String> = emptyList(),
    /** 用户自己点放行的域名：从广告拦截里挖洞，其余分流照旧。 */
    val userAllowDomains: List<String> = emptyList(),
    /**
     * 内置例外（支付/图源/正常媒体）：直连模式靠 AdBlock 最长命中
     * 放行，全开模式以前没带进来，geosite 广告集误杀图源时没人救。
     * 与用户放行不同，内置例外不压更具体的本地广告子域：
     * @@amap.com 放行地图，optimus-ads.amap.com 照拦。
     */
    val builtinAllowDomains: List<String> = emptyList(),
    /** 用户自己点拦截的域名：不受广告总开关管，点了就是要拦。 */
    val userBlockDomains: List<String> = emptyList(),
    /**
     * 指定直连的应用包名（支付、游戏等怕 VPN 出口的）。
     * 仍进 TUN 过拦截，只是不走 VPN 出口；DNS 也走直连解析。
     */
    val directPackages: List<String> = emptyList(),
    /**
     * 内地可直连的国际域名（GitHub/Steam/微软/苹果/包源一类）：
     * 不进免费 VPN 出口，DNS 直连解析、流量直连，省 VPN 带宽也更快；
     * 仍排在广告 reject 后面，拦截照拦。X 一类不在名单里，照走 VPN。
     */
    val directDomains: List<String> = emptyList(),
    /**
     * Watt 优选 IP（精确域名 -> 公网 IPv4）：全开时直连域名不再
     * 只拿直连 DNS 的答案，测速选出的最快 IP 经 hosts DNS 直接应答。
     * 只认 directDomains 名单内的域名，名单外的一律丢弃，
     * 防优选表被拿去改道任意域名。调用方只传新鲜结果，
     * 过期 IP 烘进配置会一直应答到下次重载。
     */
    val preferredHosts: Map<String, String> = emptyMap(),
    /** 内地直连 DNS。 */
    val directDns: String = "223.5.5.5",
    /** 国际 DNS，走 WireGuard 出去解析，防污染防泄漏。 */
    val remoteDns: String = "1.1.1.1",
    /** 规则集更新间隔（仅远程规则集用）。 */
    val ruleSetUpdateInterval: String = "1d",
    /**
     * 本地规则集目录（含 geoip-cn.srs / geosite-cn.srs /
     * geosite-category-ads-all.srs）。非空则规则集走本地文件，
     * 首启不联网下载——内地直连 raw.githubusercontent.com 大概率
     * 不通，远程下载会让三合一首启直接挂掉。空则退回远程下载。
     */
    val ruleSetDir: String = "",
    /**
     * 66 万广告域名表已编译成 ruleSetDir/adblock.srs 且可用。
     * 以前全开只带 geosite 广告集（几千条）+ cn 本地规则，
     * 直连模式那张 66 万表根本没进主模式，拦截强度差一截；
     * 整表内联 JSON 是 15MB、每次重载重解析，二进制规则集
     * 约 5.4MB、内核加载约 0.3 秒。ruleSetDir 为空（远程
     * 兜底）时没有这张表，不下发，退回 geosite+cn。
     */
    val bigAdBlockRuleSet: Boolean = false,
    /**
     * 66 万表专用的内置例外挖洞名单（调用方预先算好，见
     * scripts/build-adblock-ruleset.py）：只含「表内无广告
     * 子域」的例外。父域名例外（amap.com）整段挖洞会把
     * optimus-ads.amap.com 一起放行，必须不在名单里；
     * 它本身不在表内，靠不命中自然放行。用户放行不在此列，
     * 用户明说含子域，照旧整段挖。
     */
    val bigAdBlockExceptDomains: List<String> = emptyList(),
    /**
     * 当前网络自己的 DNS（路由器，IP 字面量）：内网名（nas.lan、
     * router.local、单标签、私网反向）只问它、流量直连，不进
     * 远程 DNS 泄漏内网设备名。空或不可用（见 LanDomains）时
     * 内网名在 DNS 层直接 reject 本地失败，绝不退回公共/远程 DNS。
     * 切网后调用方必须重新生成配置，旧网的路由器地址不能沿用。
     */
    val lanDns: String = "",
    val exactAdHosts: List<String> = emptyList()
)

object SingBoxConfig {

    /**
     * HTTPDNS 直连 IP 入口：SDK 不查系统 DNS、直接拿 IP 问解析，
     * 广告域名根本不进拦截层。域名入口在 cn-platform-rules 里断，
     * 这里断 IP 入口，SDK 按规范降级回系统 DNS。
     * 只收各家公开的 HTTPDNS 服务地址（阿里云/腾讯云官方文档 +
     * 社区 HTTPDNS 阻断表核对）；119.29.29.29 是公共 DNS 不收，
     * 203.107.1.0/24 整段不收、只收已知服务 IP，免得误伤同段业务。
     * 仅广告拦截开着时下发；关拦截不拦，免得白白拖慢 App 解析。
     */
    val httpDnsCidrs: List<String> = listOf(
        // 阿里云 HTTPDNS
        "203.107.1.1/32", "203.107.1.33/32", "203.107.1.65/32",
        "203.107.1.66/32", "203.107.1.97/32", "203.107.1.100/32",
        // 腾讯云 HTTPDNS 企业版（.98 HTTP / .99 HTTPS）
        "119.29.29.98/32", "119.29.29.99/32",
        // 企业微信
        "182.254.116.117/32", "182.254.118.119/32",
        // 百度 / 百度云
        "180.76.76.112/32", "180.76.76.200/32", "180.76.76.220/32",
        // 京东 / 京东云
        "101.124.19.122/32", "103.224.222.208/32",
        "2402:db40:5100:1011::5/128",
        // 美团
        "202.90.108.13/32", "202.90.110.46/32",
        // 网易
        "59.111.239.61/32", "59.111.239.62/32",
        "115.236.121.51/32", "115.236.121.195/32",
        // 微博
        "39.97.128.148/32", "39.97.130.51/32",
        // 微信
        "42.81.232.18/32", "42.187.182.106/32", "42.187.182.123/32",
        "42.187.184.154/32", "123.151.54.50/32",
        "2402:4e00:1900:1700:0:9554:1ad9:c3a/128",
        "240e:928:1400:10::25/128",
        // 知乎
        "118.89.204.198/32", "2402:4e00:1200:ed00:0:9089:6dac:96b6/128"
    )

    /**
     * 公共 DoH/DoT 写死 IP 入口：浏览器/App 内置加密 DNS 不查系统
     * DNS，广告域名漏过拦截层。入口域名在 cn-platform-rules 里断，
     * 这里断写死 IP 的，逼它降级回系统 DNS。
     * 只断 443（DoH）/853（DoT、DoQ）两个端口：53 普通 DNS 不动，
     * 所以 223.5.5.5/119.29.29.29/1.1.1.1 这些同时当普通 DNS
     * 上游的地址照常能问（本 app 自己的上游查询也不进 TUN）。
     * 只收各家公开的 anycast 服务地址；NextDNS/Control D 这类
     * 按账号分配 IP 的收不了，只靠域名层断，写死 IP 仍会漏。
     * 仅广告拦截开着时下发；关拦截不拦，不拖慢浏览器解析。
     */
    val dohCidrs: List<String> = listOf(
        // Google
        "8.8.8.8/32", "8.8.4.4/32",
        "2001:4860:4860::8888/128", "2001:4860:4860::8844/128",
        // Cloudflare（含 malware/family 变体）
        "1.1.1.1/32", "1.0.0.1/32", "1.1.1.2/32", "1.0.0.2/32",
        "1.1.1.3/32", "1.0.0.3/32",
        "2606:4700:4700::1111/128", "2606:4700:4700::1001/128",
        // Quad9
        "9.9.9.9/32", "149.112.112.112/32",
        "2620:fe::fe/128", "2620:fe::9/128",
        // AdGuard DNS（含 family/unfiltered）
        "94.140.14.14/32", "94.140.15.15/32",
        "94.140.14.15/32", "94.140.15.16/32",
        "94.140.14.140/32", "94.140.14.141/32",
        "2a10:50c0::ad1:ff/128", "2a10:50c0::ad2:ff/128",
        // OpenDNS / CleanBrowsing
        "208.67.222.222/32", "208.67.220.220/32",
        "185.228.168.9/32", "185.228.169.9/32",
        // 阿里 / 腾讯（只断 443/853，53 普通 DNS 照常）
        "223.5.5.5/32", "223.6.6.6/32", "119.29.29.29/32"
    )

    // SagerNet 官方规则集（.srs 二进制，sing-box 启动后自动下载缓存到工作目录）
    private const val GEOIP_CN =
        "https://raw.githubusercontent.com/SagerNet/sing-geoip/rule-set/geoip-cn.srs"
    private const val GEOSITE_CN =
        "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-cn.srs"
    private const val GEOSITE_ADS =
        "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-category-ads-all.srs"

    fun generate(wg: WgParams, options: SingBoxOptions = SingBoxOptions()): String {
        require(wg.peers.isNotEmpty()) { "WireGuard 配置缺服务器" }
        require(wg.addresses.isNotEmpty()) { "WireGuard 配置缺本机地址" }
        return generateInternal("wg-out", listOf(wireGuardEndpoint(wg, "peer-0")), options,
            listOf(exitCheck("wg-out", 0)), wg.ipv4Only())
    }

    private fun WgParams.ipv4Only() = addresses.none { ':' in it } ||
        peers.none { peer -> peer.allowedIps.any { ':' in it } }

    private fun exitCheck(tag: String, index: Int) =
        """{"type": "urltest", "tag": "$tag", "outbounds": ["peer-$index"], """ +
            """"url": "https://1.1.1.1/", "interval": "1m", "idle_timeout": "10m", """ +
            """"interrupt_exist_connections": false}"""

    fun generateWgPool(
        wgs: List<WgParams>,
        options: SingBoxOptions = SingBoxOptions()
    ): String {
        require(wgs.isNotEmpty()) { "WireGuard 配置缺服务器" }
        if (wgs.size == 1) return generate(wgs[0], options)
        val endpoints = wgs.mapIndexed { index, wg ->
            require(wg.peers.isNotEmpty()) { "WireGuard 配置缺服务器" }
            require(wg.addresses.isNotEmpty()) { "WireGuard 配置缺本机地址" }
            val effective = if (index == 0) wg else wg.copy(
                peers = wg.peers.map { it.copy(persistentKeepalive = 0) }
            )
            wireGuardEndpoint(effective, "peer-$index")
        }
        val tags = wgs.indices.map { "wg-$it" }
        val selector = """{"type": "selector", "tag": "vpn-auto", "outbounds": ${jsonArray(tags)}, """ +
            """"default": "wg-0", "interrupt_exist_connections": true}"""
        val checks = tags.mapIndexed { index, tag -> exitCheck(tag, index) }
        return generateInternal("vpn-auto", endpoints, options, listOf(selector) + checks, wgs.all { it.ipv4Only() })
    }

    fun generateOpenVpn(
        ovpn: OpenVpnParams,
        options: SingBoxOptions = SingBoxOptions()
    ): String {
        require(ovpn.servers.isNotEmpty()) { "OpenVPN 配置缺服务器" }
        require(ovpn.ca.isNotBlank()) { "OpenVPN 配置缺 CA" }
        return generateInternal("ovpn-out", listOf(openVpnEndpoint(ovpn)), options, listOf(exitCheck("ovpn-out", 0)))
    }

    private fun wireGuardEndpoint(wg: WgParams, tag: String): String = buildString {
        append("""    "type": "wireguard", "tag": "$tag", "system": false,""").append('\n')
        append("""    "mtu": ${wg.mtu}, "address": ${jsonArray(wg.addresses)},""").append('\n')
        append("""    "private_key": ${jsonString(wg.privateKey)},""").append('\n')
        append("""    "peers": [""").append('\n')
        append(wg.peers.joinToString(",\n") { p ->
            buildString {
                append("""      {"address": ${jsonString(p.address)}, "port": ${p.port}, """)
                append(""""public_key": ${jsonString(p.publicKey)}, """)
                if (p.preSharedKey.isNotEmpty()) {
                    append(""""pre_shared_key": ${jsonString(p.preSharedKey)}, """)
                }
                append(""""allowed_ips": ${jsonArray(p.allowedIps)}, """)
                append(""""persistent_keepalive_interval": ${p.persistentKeepalive}}""")
            }
        }).append('\n')
        append("    ]")
    }

    private fun openVpnEndpoint(ovpn: OpenVpnParams): String = buildString {
        // sing-box 1.14+ openvpn-client endpoint；证书/密钥按行拆成字符串数组
        append("""    "type": "openvpn-client", "tag": "peer-0", "system": false,""").append('\n')
        if (ovpn.servers.size == 1) {
            val s = ovpn.servers[0]
            append("""    "server": ${jsonString(s.host)}, "server_port": ${s.port}, """)
            append(""""network": ${jsonString(s.network)},""").append('\n')
        } else {
            append("""    "servers": [""")
            append(ovpn.servers.joinToString(", ") { s ->
                """{"server": ${jsonString(s.host)}, "server_port": ${s.port}, """ +
                    """"network": ${jsonString(s.network)}}"""
            })
            append("],\n")
            if (ovpn.remoteRandom) append("""    "remote_random": true,""").append('\n')
        }
        if (ovpn.username.isNotEmpty()) {
            append("""    "username": ${jsonString(ovpn.username)}, """)
            append(""""password": ${jsonString(ovpn.password)},""").append('\n')
        }
        append("""    "tls": {""").append('\n')
        val tls = mutableListOf<String>()
        if (ovpn.serverName.isNotEmpty()) {
            tls += """      "server_name": ${jsonString(ovpn.serverName)}"""
            if (ovpn.serverNameType.isNotEmpty()) {
                tls += """      "server_name_type": ${jsonString(ovpn.serverNameType)}"""
            }
        }
        if (ovpn.remoteCertTls.isNotEmpty()) {
            tls += "      \"remote_certificate_tls\": ${jsonString(ovpn.remoteCertTls)}"
        }
        tls += """      "certificate": ${jsonLines(ovpn.ca)}"""
        if (ovpn.clientCert.isNotEmpty()) {
            tls += """      "client_certificate": ${jsonLines(ovpn.clientCert)}"""
            tls += """      "client_key": ${jsonLines(ovpn.clientKey)}"""
        }
        if (ovpn.tlsVersionMin.isNotEmpty()) {
            tls += """      "version_min": ${jsonString(ovpn.tlsVersionMin)}"""
        }
        if (ovpn.tlsCipher.isNotEmpty()) {
            tls += """      "cipher": ${jsonString(ovpn.tlsCipher)}"""
        }
        if (ovpn.controlWrapType.isNotEmpty()) {
            val wrap = mutableListOf(
                """        "type": ${jsonString(ovpn.controlWrapType)}""",
                """        "key": ${jsonLines(ovpn.controlWrapKey)}"""
            )
            if (ovpn.controlWrapDirection.isNotEmpty()) {
                wrap += """        "direction": ${jsonString(ovpn.controlWrapDirection)}"""
            }
            tls += "      \"control_wrap\": {\n" + wrap.joinToString(",\n") + "\n      }"
        }
        append(tls.joinToString(",\n")).append('\n')
        append("    }")
        val extra = mutableListOf<String>()
        if (ovpn.dataCiphers.isNotEmpty()) {
            extra += """    "data_ciphers": ${jsonArray(ovpn.dataCiphers)}"""
        }
        if (ovpn.dataCiphersFallback.isNotEmpty()) {
            extra += """    "data_ciphers_fallback": ${jsonString(ovpn.dataCiphersFallback)}"""
        }
        if (ovpn.auth.isNotEmpty()) extra += """    "auth": ${jsonString(ovpn.auth)}"""
        if (ovpn.mssFix > 0) extra += """    "mss_fix": ${ovpn.mssFix}"""
        if (ovpn.mtu > 0) extra += """    "mtu": ${ovpn.mtu}"""
        if (ovpn.compression.isNotEmpty()) {
            extra += """    "compression": ${jsonString(ovpn.compression)}"""
        }
        if (ovpn.compressionLzo.isNotEmpty()) {
            extra += """    "compression_lzo": ${jsonString(ovpn.compressionLzo)}"""
        }
        // 非 stub 压缩与默认 allow_compression=no 冲突，配置里写了就放行
        val compressing = ovpn.compression !in listOf("", "none", "no", "stub", "stub-v2", "disabled", "off") ||
            ovpn.compressionLzo !in listOf("", "none", "no", "disabled", "off")
        if (compressing) extra += "    \"allow_compression\": \"yes\""
        if (ovpn.pingIntervalSec > 0) {
            extra += "    \"ping_interval\": \"${ovpn.pingIntervalSec}s\""
        }
        if (ovpn.pingRestartSec > 0) {
            extra += "    \"ping_restart\": \"${ovpn.pingRestartSec}s\""
        }
        if (ovpn.pingRestartDisabled) {
            extra += "    \"ping_restart_disabled\": true"
        }
        if (ovpn.renegotiateSec > 0) {
            extra += "    \"renegotiate_interval\": \"${ovpn.renegotiateSec}s\""
        }
        if (ovpn.renegotiateDisabled) {
            extra += "    \"renegotiate_disabled\": true"
        }
        if (ovpn.explicitExitNotify > 0) {
            extra += """    "explicit_exit_notify": ${ovpn.explicitExitNotify}"""
        }
        // 国际流量全走这个 endpoint；服务器没推默认路由也照走
        extra += """    "routes": ["0.0.0.0/0", "::/0"]"""
        append(",\n").append(extra.joinToString(",\n"))
    }

    private fun generateInternal(
        outTag: String,
        endpoints: List<String>,
        options: SingBoxOptions,
        extraOutbounds: List<String>,
        remoteIpv4Only: Boolean = false
    ): String {
        val b = StringBuilder()
        b.append("{\n")
        b.append("""  "log": {"level": "warn", "timestamp": true},""").append('\n')

        // ---- DNS：广告 reject，内地直连解析，国际走 WG 解析 ----
        val directDomains = cleanDomains(options.directDomains)
        val preferredHosts = cleanPreferredHosts(options.preferredHosts, directDomains)
        // 例外挖洞分两层：geosite 集里有什么域名不知道，内置例外
        // 全挖，免得图源/支付被误杀；本地广告表是明账，内置例外
        // 若是某条广告子域的父域名就不挖那条（更具体的广告赢，
        // 与直连 AdBlock 最长命中同口径），同级/更具体的例外照挖。
        // 用户放行是明说含子域，两层都挖。
        val localAdDomains = cleanDomains(options.localAdDomains)
        val userAllow = cleanDomains(options.userAllowDomains)
        val builtinAllow = cleanDomains(options.builtinAllowDomains)
        val geositeExcept = (userAllow + builtinAllow).distinct()
        val exactAdHosts = cleanDomains(options.exactAdHosts)
        val localExcept = (userAllow + builtinAllow.filter { allow ->
            localAdDomains.none { it.endsWith(".$allow") }
        }).distinct()
        // 66 万表规则集：只在本地目录可用时下发（远程兜底没这张表）。
        // 挖洞名单由调用方按表内容预先算好，这里只并上用户放行。
        val bigAdBlock = options.adBlock && options.bigAdBlockRuleSet &&
            options.ruleSetDir.isNotBlank()
        val bigExcept = (userAllow +
            cleanDomains(options.bigAdBlockExceptDomains)).distinct()
        b.append("""  "dns": {""").append('\n')
        b.append("""    "servers": [""").append('\n')
        val useRemoteDoh = options.remoteDns == "1.1.1.1"
        fun remoteDoh(tag: String, server: String) =
            """      {"type": "https", "tag": "$tag", "server": "$server", "detour": "$outTag", """ +
                """"tls": {"enabled": true, "server_name": "cloudflare-dns.com"}}"""
        val dnsServers = mutableListOf(
            """      {"type": "udp", "tag": "dns-direct", "server": "${options.directDns}"}"""
        )
        if (useRemoteDoh) {
            dnsServers += remoteDoh("dns-remote", "1.1.1.1")
            dnsServers += remoteDoh("dns-standby", "1.0.0.1")
        } else {
            dnsServers += """      {"type": "udp", "tag": "dns-remote", "server": ${jsonString(options.remoteDns)}, "detour": "$outTag"}"""
        }
        if (preferredHosts.isNotEmpty()) {
            val predefined = preferredHosts.entries.joinToString(", ") { (host, ip) ->
                "${jsonString(host)}: [${jsonString(ip)}]"
            }
            dnsServers += """      {"type": "hosts", "tag": "dns-watt", "predefined": {$predefined}}"""
        }
        val lanDns = options.lanDns.trim().takeIf { LanDomains.usableLanDns(it) }
        if (lanDns != null) {
            dnsServers += """      {"type": "udp", "tag": "dns-lan", "server": ${jsonString(lanDns)}}"""
        }
        b.append(dnsServers.joinToString(",\n")).append('\n')
        b.append("    ],\n")
        b.append("""    "rules": [""").append('\n')
        val dnsRules = mutableListOf<String>()
        val filterRules = userBlockRules(options, userAllow).toMutableList()
        if (options.adBlock) {
            filterRules += rejectRule(
                """"rule_set": ["geosite-ads"]""", geositeExcept
            )
            if (bigAdBlock) {
                filterRules += rejectRule(
                    """"rule_set": ["adblock-big"]""", bigExcept
                )
            }
            if (localAdDomains.isNotEmpty()) {
                filterRules += rejectRule(
                    """"domain_suffix": ${jsonArray(localAdDomains)}""",
                    localExcept
                )
            }
            if (exactAdHosts.isNotEmpty()) {
                filterRules += rejectRule(""""domain": ${jsonArray(exactAdHosts)}""", geositeExcept)
            }
        }
        dnsRules += filterRules
        // 内网名排在用户拦截/广告 reject 后面（点了拦截照拦），
        // 只问路由器 DNS；没路由器 DNS 就 reject 本地失败，
        // 不送远程 DNS 泄漏内网设备名、也不送直连公共 DNS 白问。
        // 单标签主机名（nas、router）domain_suffix 匹配不了，用正则。
        val lanDnsAction = if (lanDns != null) {
            """"server": "dns-lan""""
        } else {
            """"action": "reject""""
        }
        dnsRules += """      {"domain_suffix": ${jsonArray(LanDomains.allSuffixes)}, $lanDnsAction}"""
        dnsRules += """      {"domain_regex": ["^[^.]+$"], $lanDnsAction}"""
        // 优选 IP 精确域名先走 hosts 应答，排在广告 reject 后面：
        // 用户拦截/广告拦截照拦，优选不等于放行。AAAA/HTTPS 等
        // hosts 里没有的记录回空，浏览器退回 A 用优选 IP，
        // ipv4hint 也绕不过去（与直连模式压 SVCB 同理）
        if (preferredHosts.isNotEmpty()) {
            dnsRules += """      {"domain": ${jsonArray(preferredHosts.keys.toList())}, "server": "dns-watt"}"""
        }
        // 直连名单域名直连解析，排在广告 reject 后面：拦截照拦，
        // 也不走远程 DNS 拿境外答案再绕 VPN 回来
        if (directDomains.isNotEmpty()) {
            dnsRules += """      {"domain_suffix": ${jsonArray(directDomains)}, "server": "dns-direct"}"""
        }
        // 直连应用的 DNS 也直连解析，排在广告 reject 后面：拦截照拦
        val directPkgs = cleanPackages(options.directPackages)
        if (directPkgs.isNotEmpty()) {
            dnsRules += """      {"package_name": ${jsonArray(directPkgs)}, "server": "dns-direct"}"""
        }
        dnsRules += """      {"rule_set": ["geosite-cn"], "server": "dns-direct"}"""
        if (remoteIpv4Only) {
            dnsRules += """      {"query_type": ["AAAA"], "action": "predefined", "rcode": "NOERROR"}"""
        }
        if (useRemoteDoh) {
            dnsRules += """      {"domain_regex": [".+"], "server": "dns-remote", "action": "evaluate", "timeout": "2s"}"""
            dnsRules += """      {"match_response": true, "response_rcode": "SERVFAIL", "server": "dns-standby", "timeout": "3s"}"""
            dnsRules += """      {"match_response": true, "action": "respond"}"""
            dnsRules += """      {"domain_regex": [".+"], "server": "dns-standby", "timeout": "3s"}"""
        } else {
            dnsRules += """      {"domain_regex": [".+"], "server": "dns-remote"}"""
        }
        b.append(dnsRules.joinToString(",\n")).append('\n')
        b.append("    ],\n")
        b.append("""    "final": "dns-remote", "reverse_mapping": true, "strategy": "prefer_ipv4"""").append('\n')
        b.append("  },\n")

        // ---- TUN 入站：安卓上由 VpnService 提供 fd，libbox 平台接口接管 ----
        b.append("""  "inbounds": [{""").append('\n')
        b.append("""    "type": "tun", "tag": "tun-in",""").append('\n')
        b.append("""    "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"],""").append('\n')
        b.append("""    "mtu": 9000, "auto_route": true, "strict_route": true, "stack": "mixed"""").append('\n')
        b.append("  }],\n")

        // ---- VPN endpoint（WireGuard / OpenVPN，sing-box 1.11+/1.14+）----
        b.append("""  "endpoints": [""").append('\n')
        b.append(endpoints.joinToString(",\n") { "  {\n$it\n  }" }).append('\n')
        b.append("  ],\n")

        val outbounds = listOf("""{"type": "direct", "tag": "direct"}""") + extraOutbounds
        b.append("""  "outbounds": [${outbounds.joinToString(", ")}],""").append('\n')

        // ---- 路由：私网直连 → 广告 block → 内地直连 → 其余 WG ----
        b.append("""  "route": {""").append('\n')
        b.append("""    "rules": [""").append('\n')
        val routeRules = mutableListOf<String>()
        routeRules += """      {"action": "sniff"}"""
        routeRules += """      {"protocol": "dns", "action": "hijack-dns"}"""
        routeRules += """      {"ip_is_private": true, "outbound": "direct"}"""
        routeRules += filterRules
        if (options.adBlock) {
            // HTTPDNS 直连 IP：域名规则管不着，路由层按 IP 断，
            // 逼 SDK 降级回系统 DNS，广告域名才进得了拦截层
            routeRules += """      {"ip_cidr": ${jsonArray(httpDnsCidrs)}, "action": "reject"}"""
            // 公共 DoH/DoT 写死 IP：只断 443/853，53 普通 DNS 不动，
            // 逼浏览器/App 内置加密 DNS 降级回系统 DNS 过拦截层
            routeRules += """      {"ip_cidr": ${jsonArray(dohCidrs)}, "port": [443, 853], "action": "reject"}"""
        }
        // 内网名流量直连不进 VPN（解析出私网 IP 时 ip_is_private
        // 已先直连，这条兜住路由器给公网 IP 的 split-horizon 情况），
        // 同样排在广告 reject 后面：内网名不等于放行
        routeRules += """      {"domain_suffix": ${jsonArray(LanDomains.allSuffixes)}, "outbound": "direct"}"""
        routeRules += """      {"domain_regex": ["^[^.]+$"], "outbound": "direct"}"""
        // 直连名单域名不走 VPN 出口，排在广告/HTTPDNS/DoH reject 后面
        if (directDomains.isNotEmpty()) {
            routeRules += """      {"domain_suffix": ${jsonArray(directDomains)}, "outbound": "direct"}"""
        }
        // 直连应用排在广告 reject 后面：不走 VPN 出口，但广告照拦
        if (directPkgs.isNotEmpty()) {
            routeRules += """      {"package_name": ${jsonArray(directPkgs)}, "outbound": "direct"}"""
        }
        routeRules += """      {"rule_set": ["geosite-cn"], "outbound": "direct"}"""
        routeRules += """      {"domain_regex": [".+"], "outbound": "$outTag"}"""
        routeRules += """      {"rule_set": ["geoip-cn"], "outbound": "direct"}"""
        b.append(routeRules.joinToString(",\n")).append('\n')
        b.append("    ],\n")
        b.append("""    "rule_set": [""").append('\n')
        val sets = mutableListOf(
            ruleSet("geoip-cn", GEOIP_CN, options),
            ruleSet("geosite-cn", GEOSITE_CN, options)
        )
        if (options.adBlock) sets += ruleSet("geosite-ads", GEOSITE_ADS, options)
        if (bigAdBlock) {
            val dir = options.ruleSetDir.trimEnd('/', '\\')
            sets += """      {"type": "local", "tag": "adblock-big", "format": "binary", """ +
                """"path": ${jsonString("$dir/adblock.srs")}}"""
        }
        b.append(sets.joinToString(",\n")).append('\n')
        b.append("    ],\n")
        b.append("""    "final": "$outTag", "auto_detect_interface": true, "default_domain_resolver": "dns-direct"""").append('\n')
        b.append("  }\n")
        b.append("}\n")
        return b.toString()
    }

    /** 只放行长得像包名的（字母开头、点分段），防坏输入拼进 JSON。 */
    private fun cleanPackages(packages: List<String>): List<String> {
        val pattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")
        return packages.map { it.trim() }.filter { pattern.matches(it) }.distinct()
    }

    /** 只放行长得像域名的，防坏输入拼进 JSON。 */
    private fun cleanDomains(domains: List<String>): List<String> =
        domains.map { it.trim().trimEnd('.').lowercase() }
            .filter { it.contains('.') && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '.' } }
            .distinct()

    /**
     * 优选表只留直连名单内的精确域名 + 公网 IPv4，按域名排序
     * 让生成结果稳定。名单外域名、私网/保留 IP、坏格式一律丢：
     * 优选是选路优化，不能变成改道任意域名的后门。
     */
    private fun cleanPreferredHosts(
        hosts: Map<String, String>,
        directDomains: List<String>
    ): Map<String, String> =
        hosts.entries.mapNotNull { (host, ip) ->
            val cleanHost = cleanDomains(listOf(host)).firstOrNull()
                ?: return@mapNotNull null
            val cleanIp = ip.trim()
            val inDirect = directDomains.any {
                cleanHost == it || cleanHost.endsWith(".$it")
            }
            if (!inDirect || !isPublicIpv4(cleanIp)) null
            else cleanHost to cleanIp
        }.toMap().toSortedMap()

    /** 与 app 侧 WattRoute.isPublicIpv4 同口径，core 独立一份保可移植。 */
    private fun isPublicIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            if (part.isEmpty() || part.any { !it.isDigit() }) return false
            if (part.length > 1 && part[0] == '0') return false
            part.toIntOrNull() ?: return false
        }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        val c = octets[2]
        return when {
            a == 0 || a == 10 || a == 127 -> false
            a == 100 && b in 64..127 -> false
            a == 172 && b in 16..31 -> false
            a == 192 && b == 168 -> false
            a == 169 && b == 254 -> false
            a == 192 && b == 0 && c == 0 -> false
            a == 192 && b == 0 && c == 2 -> false
            a == 198 && b == 51 && c == 100 -> false
            a == 203 && b == 0 && c == 113 -> false
            a == 198 && b in 18..19 -> false
            a == 192 && b == 88 && c == 99 -> false
            a >= 224 -> false
            else -> true
        }
    }

    /**
     * 拦截规则，用户放行域名用 invert 挖洞：放行的域名照常走后面的
     * 内地直连/国际 VPN 分流，不被强行改道。
     */
    private fun rejectRule(match: String, exceptDomains: List<String>): String =
        if (exceptDomains.isEmpty()) {
            """      {$match, "action": "reject"}"""
        } else {
            """      {"type": "logical", "mode": "and", "rules": [{$match}, """ +
                """{"domain_suffix": ${jsonArray(exceptDomains)}, "invert": true}], """ +
                """"action": "reject"}"""
        }

    private fun userBlockRules(options: SingBoxOptions, allows: List<String>): List<String> {
        val blocks = cleanDomains(options.userBlockDomains).toSet()
        if (blocks.isEmpty()) return emptyList()
        val exceptions = mutableMapOf<String, MutableList<String>>()
        for (allow in allows) {
            var parent = allow.substringAfter('.', "")
            while (parent.isNotEmpty()) {
                if (parent in blocks) exceptions.getOrPut(parent) { mutableListOf() }.add(allow)
                parent = parent.substringAfter('.', "")
            }
        }
        val rules = mutableListOf<String>()
        val simple = blocks.filterNot { it in exceptions }
        if (simple.isNotEmpty()) rules += rejectRule(""""domain_suffix": ${jsonArray(simple)}""", emptyList())
        for ((block, holes) in exceptions) {
            rules += rejectRule(""""domain_suffix": ${jsonArray(listOf(block))}""", holes)
        }
        return rules
    }

    private fun ruleSet(tag: String, url: String, options: SingBoxOptions): String {
        val dir = options.ruleSetDir.trimEnd('/', '\\')
        if (dir.isNotEmpty()) {
            // 本地文件名与远程一致：geosite-ads 对应 geosite-category-ads-all.srs
            val file = if (tag == "geosite-ads") "geosite-category-ads-all.srs" else "$tag.srs"
            return """      {"type": "local", "tag": "$tag", "format": "binary", """ +
                """"path": ${jsonString("$dir/$file")}}"""
        }
        return """      {"type": "remote", "tag": "$tag", "format": "binary", "url": "$url", """ +
            """"download_detour": "direct", "update_interval": "${options.ruleSetUpdateInterval}"}"""
    }

    /** PEM/静态密钥按行拆成字符串数组（sing-box 证书字段的形态）。 */
    private fun jsonLines(text: String): String =
        jsonArray(text.trim().lines().map { it.trim() }.filter { it.isNotEmpty() })

    private fun jsonArray(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]") { jsonString(it) }

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }
}

/**
 * 从 WireGuard .conf 原文解析出生成 sing-box 配置需要的全部参数（含私钥）。
 * 只在内存里用，解析结果不许进 UI/日志。
 */
fun parseWgParams(text: String): WgParams? {
    var section = ""
    var privateKey = ""
    var addresses = listOf<String>()
    var dns = listOf<String>()
    var mtu = 1280
    // peer 字段
    var peerAddress = ""
    var peerPort = 0
    var publicKey = ""
    var preSharedKey = ""
    var allowedIps = listOf("0.0.0.0/0", "::/0")
    var keepalive = 25
    val peers = mutableListOf<WgPeerParams>()

    fun flushPeer() {
        if (publicKey.isNotEmpty() && peerAddress.isNotEmpty() && peerPort > 0) {
            peers += WgPeerParams(peerAddress, peerPort, publicKey, preSharedKey, allowedIps, keepalive)
        }
        peerAddress = ""; peerPort = 0; publicKey = ""; preSharedKey = ""
        allowedIps = listOf("0.0.0.0/0", "::/0"); keepalive = 25
    }

    for (raw in text.lineSequence()) {
        val line = raw.substringBefore('#').trim()
        if (line.isEmpty()) continue
        if (line.startsWith("[") && line.endsWith("]")) {
            if (section == "peer") flushPeer()
            section = line.trim('[', ']').lowercase()
            continue
        }
        val key = line.substringBefore('=').trim().lowercase()
        val value = line.substringAfter('=', "").trim()
        when (section) {
            "interface" -> when (key) {
                "privatekey" -> privateKey = value
                "address" -> addresses = splitList(value)
                "dns" -> dns = splitList(value)
                "mtu" -> mtu = value.toIntOrNull() ?: mtu
            }
            "peer" -> when (key) {
                "endpoint" -> {
                    // host:port，IPv6 是 [::1]:51820
                    val host: String
                    val port: String
                    if (value.startsWith("[")) {
                        host = value.substringAfter('[').substringBefore(']')
                        port = value.substringAfter("]:", "")
                    } else {
                        host = value.substringBeforeLast(':')
                        port = value.substringAfterLast(':', "")
                    }
                    peerAddress = host
                    peerPort = port.toIntOrNull() ?: 0
                }
                "publickey" -> publicKey = value
                "presharedkey" -> preSharedKey = value
                "allowedips" -> allowedIps = splitList(value)
                "persistentkeepalive" -> keepalive = value.toIntOrNull() ?: keepalive
            }
        }
    }
    if (section == "peer") flushPeer()
    if (privateKey.isEmpty() || addresses.isEmpty() || peers.isEmpty()) return null
    return WgParams(privateKey, addresses, dns, mtu, peers)
}

private fun splitList(value: String): List<String> =
    value.split(',').map { it.trim() }.filter { it.isNotEmpty() }

/**
 * 从 OpenVPN .ovpn 原文解析出生成 sing-box 配置需要的参数（含私钥/密码）。
 * 只在内存里用，解析结果不许进 UI/日志。连不了的形态直接说清原因，
 * 不生成一份注定失败的配置让用户猜：
 *  - 证书/密钥写的是外部文件路径（手机上没有那个文件）
 *  - auth-user-pass 没内联账号密码（Proton 的 .ovpn 就是这样）
 *  - dev tap / 静态密钥 / pkcs12 / scramble（sing-box 不支持）
 */
fun parseOpenVpnParams(text: String): OpenVpnParse {
    val blocks = mutableMapOf<String, String>()
    val directives = mutableListOf<List<String>>()
    var blockName: String? = null
    val blockBody = StringBuilder()
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        val current = blockName
        if (current != null) {
            if (line.equals("</$current>", ignoreCase = true)) {
                blocks[current] = blockBody.toString().trim()
                blockName = null
                blockBody.clear()
            } else {
                blockBody.append(raw).append('\n')
            }
            continue
        }
        if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
        val open = Regex("^<([a-z0-9-]+)>$", RegexOption.IGNORE_CASE)
            .matchEntire(line)?.groupValues?.get(1)?.lowercase()
        if (open != null) {
            blockName = open
            continue
        }
        directives += tokenizeOvpn(line)
    }
    if (blockName != null) return OpenVpnParse.Err("OpenVPN 配置不完整")

    var proto = "udp"
    val remotes = mutableListOf<Triple<String, Int, String>>()
    var remoteRandom = false
    var needsCredentials = false
    var externalMaterial = false
    var keyDirection = ""
    var dataCiphers = listOf<String>()
    var fallback = ""
    var auth = ""
    var mssFix = 0
    var mtu = 0
    var compression = ""
    var compressionLzo = ""
var ping = 0
    var pingRestart = 0
    var pingRestartDisabled = false
    var renegSec = 0
    var renegDisabled = false
    var remoteCertTls = ""
    var exitNotify = 0
    var serverName = ""
    var serverNameType = ""
    var tlsVersionMin = ""
    var tlsCipher = ""

    for (tokens in directives) {
        if (tokens.isEmpty()) continue
        val arg = tokens.getOrNull(1).orEmpty()
        when (tokens[0].lowercase()) {
            "dev" -> if (arg.lowercase().startsWith("tap")) {
                return OpenVpnParse.Err("OpenVPN tap 模式连不了")
            }
            "proto" -> proto = normalizeProto(arg) ?: proto
            "remote" -> {
                if (arg.isEmpty()) continue
                var port = 1194
                var network = ""
                for (extra in tokens.drop(2)) {
                    val asPort = extra.toIntOrNull()
                    val asProto = normalizeProto(extra)
                    if (asPort != null && asPort in 1..65535) port = asPort
                    else if (asProto != null) network = asProto
                }
                remotes += Triple(arg, port, network)
            }
            "remote-random" -> remoteRandom = true
            "auth-user-pass" -> needsCredentials = true
            "ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2" -> {
                // 指令带文件路径且没有对应内联块：手机上找不到那个文件
                val block = blocks[tokens[0].lowercase()]
                if (arg.isNotEmpty() && block.isNullOrBlank()) externalMaterial = true
                if (tokens[0].lowercase() == "tls-auth") {
                    keyDirection = when (tokens.getOrNull(2)) {
                        "0" -> "server"; "1" -> "client"; else -> keyDirection
                    }
                }
            }
            "pkcs12" -> return OpenVpnParse.Err("OpenVPN 证书格式不支持")
            "secret" -> return OpenVpnParse.Err("OpenVPN 静态密钥不支持")
            "scramble" -> return OpenVpnParse.Err("OpenVPN 配置不支持")
            "key-direction" -> keyDirection = when (arg) {
                "0" -> "server"; "1" -> "client"; else -> keyDirection
            }
            "cipher" -> if (arg.isNotEmpty() && !arg.equals("none", true)) fallback = arg
            "data-ciphers" -> dataCiphers =
                arg.split(':', ',').map { it.trim() }.filter { it.isNotEmpty() }
            "data-ciphers-fallback" -> fallback = arg
            "auth" -> auth = arg
            "mssfix" -> mssFix = arg.toIntOrNull() ?: 0
            "tun-mtu" -> mtu = arg.toIntOrNull() ?: 0
            "compress" -> compression = arg.ifEmpty { "lz4" }.lowercase()
            "comp-lzo" -> compressionLzo = arg.ifEmpty { "yes" }.lowercase()
            "ping" -> ping = arg.toIntOrNull() ?: 0
            "ping-restart" -> {
                // 0 = 不因沉默重启（Proton 写法），不是超时 0 秒
                pingRestart = arg.toIntOrNull() ?: 0
                pingRestartDisabled = arg == "0"
            }
            "reneg-sec" -> {
                renegSec = arg.toIntOrNull() ?: 0
                renegDisabled = arg == "0"
            }
            "explicit-exit-notify" -> exitNotify = arg.toIntOrNull() ?: 1
            "verify-x509-name" -> {
                serverName = arg
                serverNameType = tokens.getOrNull(2)?.lowercase()
                    ?.takeIf { it in listOf("subject", "name", "name-prefix") }
                    .orEmpty()
            }
            "remote-cert-tls" -> remoteCertTls =
                arg.lowercase().takeIf { it in listOf("server", "client", "none") }
                    .orEmpty()
            "tls-version-min" -> tlsVersionMin = arg
            "tls-cipher" -> tlsCipher = arg
        }
    }

    if (remotes.isEmpty()) return OpenVpnParse.Err("OpenVPN 缺服务器")
    val ca = blocks["ca"].orEmpty()
    if (ca.isBlank()) {
        return OpenVpnParse.Err(
            if (externalMaterial) "证书不在配置里" else "OpenVPN 缺证书"
        )
    }
    if (externalMaterial) return OpenVpnParse.Err("证书不在配置里")
    val clientCert = blocks["cert"].orEmpty()
    val clientKey = blocks["key"].orEmpty()
    if (clientCert.isBlank() != clientKey.isBlank()) {
        return OpenVpnParse.Err("OpenVPN 证书不完整")
    }
    val credentialLines = blocks["auth-user-pass"]
        ?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }
        .orEmpty()
    val username = credentialLines.getOrNull(0).orEmpty()
    val password = credentialLines.getOrNull(1).orEmpty()
    if (needsCredentials && username.isEmpty()) {
        return OpenVpnParse.Err("OpenVPN 缺账号密码")
    }
    val wrap = listOf(
        "tls-auth" to "tls_auth",
        "tls-crypt" to "tls_crypt",
        "tls-crypt-v2" to "tls_crypt_v2"
    ).firstOrNull { blocks[it.first].orEmpty().isNotBlank() }

    return OpenVpnParse.Ok(
        OpenVpnParams(
            servers = remotes.map { (host, port, network) ->
                OpenVpnServer(host, port, network.ifEmpty { proto })
            },
            remoteRandom = remoteRandom,
            username = username,
            password = password,
            ca = ca,
            clientCert = clientCert,
            clientKey = clientKey,
            controlWrapType = wrap?.second.orEmpty(),
            controlWrapKey = wrap?.let { blocks[it.first] }.orEmpty(),
            controlWrapDirection = if (wrap?.second == "tls_auth") keyDirection else "",
            serverName = serverName,
            serverNameType = serverNameType,
            remoteCertTls = remoteCertTls,
            tlsVersionMin = tlsVersionMin,
            tlsCipher = tlsCipher,
            dataCiphers = dataCiphers,
            dataCiphersFallback = fallback,
            auth = auth,
            mssFix = mssFix,
            mtu = mtu,
            compression = compression,
            compressionLzo = compressionLzo,
            pingIntervalSec = ping,
            pingRestartSec = pingRestart,
            pingRestartDisabled = pingRestartDisabled,
            renegotiateSec = renegSec,
            renegotiateDisabled = renegDisabled,
            explicitExitNotify = exitNotify
        )
    )
}

private fun normalizeProto(value: String): String? =
    when (value.lowercase()) {
        "udp", "udp4", "udp6" -> "udp"
        "tcp", "tcp4", "tcp6", "tcp-client" -> "tcp"
        else -> null
    }

/** .ovpn 一行拆词：支持双引号包住带空格的值（verify-x509-name 常见）。 */
private fun tokenizeOvpn(line: String): List<String> {
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var quoted = false
    for (c in line) {
        when {
            c == '"' -> quoted = !quoted
            c.isWhitespace() && !quoted -> {
                if (current.isNotEmpty()) {
                    tokens += current.toString()
                    current.clear()
                }
            }
            else -> current.append(c)
        }
    }
    if (current.isNotEmpty()) tokens += current.toString()
    return tokens
}
