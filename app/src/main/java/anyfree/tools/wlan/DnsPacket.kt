package anyfree.tools.wlan

/**
 * 最小 IP/UDP/DNS 解析与拼包，只服务本地通道。
 * IPv4、IPv6 都认：双栈网络下系统可能拿 IPv6 DNS 服务器地址查询，
 * 通道只认 IPv4 的话这类查询不进通道，拦截和抓包都会漏。
 * 不处理分片和 IPv6 扩展头：通道只路由 DNS 服务器地址，
 * 正常解析器发来的查询就是裸 UDP，形态不对的一律不认。
 */
object DnsPacket {

    data class Query(
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val srcPort: Int,
        val dstPort: Int,
        val dnsPayload: ByteArray,
        val host: String,
        val qtype: Int,
        /** 4 或 6，决定应答按哪种 IP 头包回去。 */
        val ipVersion: Int = 4
    ) {
        val qtypeLabel: String
            get() = when (qtype) {
                1 -> "A"
                28 -> "AAAA"
                5 -> "CNAME"
                15 -> "MX"
                16 -> "TXT"
                64 -> "SVCB"
                65 -> "HTTPS"
                else -> "类型$qtype"
            }
    }

    /** 解析一个 IP 包，是发往 53 端口的 UDP DNS 查询就返回，否则 null。 */
    fun parseQuery(packet: ByteArray, length: Int): Query? {
        if (length < 28 || length > packet.size) return null
        return when ((packet[0].toInt() shr 4) and 0x0F) {
            4 -> parseQueryV4(packet, length)
            6 -> parseQueryV6(packet, length)
            else -> null
        }
    }

    private fun parseQueryV4(packet: ByteArray, length: Int): Query? {
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl + 8) return null
        // 分片包的载荷不是完整 UDP 头，硬解析会把碎片当查询
        val flagsAndOffset = u16(packet, 6)
        if (flagsAndOffset and 0x2000 != 0 || flagsAndOffset and 0x1FFF != 0) return null
        if (packet[9].toInt() and 0xFF != 17) return null // 只处理 UDP
        // IP 总长度是包的真实边界，读到的字节可能比它多（尾部填充）
        val totalLength = u16(packet, 2)
        val packetEnd = if (totalLength in (ihl + 8)..length) totalLength else length
        // 源/目地址先只记偏移：不是 53 端口、问题段不合法的包
        // （写死 DoQ 一类进通道的）不白拷两份地址字节
        return parseUdpDns(
            packet, ihl, packetEnd,
            srcIpOffset = 12, dstIpOffset = 16, ipLength = 4, ipVersion = 4
        )
    }

    private fun parseQueryV6(packet: ByteArray, length: Int): Query? {
        if (length < 48) return null
        // 下一头不是 UDP（带扩展头/分片）不认，正常解析器不会这么发
        if (packet[6].toInt() and 0xFF != 17) return null
        val payloadLength = u16(packet, 4)
        // 载荷长度 0 是超大包（jumbogram）标记，DNS 查询不会用，按实际读到算
        val packetEnd = if (payloadLength > 0) {
            (40 + payloadLength).coerceAtMost(length)
        } else {
            length
        }
        if (packetEnd < 48) return null
        return parseUdpDns(
            packet, 40, packetEnd,
            srcIpOffset = 8, dstIpOffset = 24, ipLength = 16, ipVersion = 6
        )
    }

    private fun parseUdpDns(
        packet: ByteArray,
        udpStart: Int,
        packetEnd: Int,
        srcIpOffset: Int,
        dstIpOffset: Int,
        ipLength: Int,
        ipVersion: Int
    ): Query? {
        val srcPort = u16(packet, udpStart)
        val dstPort = u16(packet, udpStart + 2)
        if (dstPort != 53) return null
        val udpLength = u16(packet, udpStart + 4)
        if (udpLength < 8) return null
        val dnsStart = udpStart + 8
        val dnsLength = (udpLength - 8).coerceAtMost(packetEnd - dnsStart)
        if (dnsLength < 12) return null
        val dns = packet.copyOfRange(dnsStart, dnsStart + dnsLength)
        val (host, qtype) = parseQuestion(dns) ?: return null
        // 确认是真查询了才拷源/目地址，读线程每包少两份小分配
        return Query(
            packet.copyOfRange(srcIpOffset, srcIpOffset + ipLength),
            packet.copyOfRange(dstIpOffset, dstIpOffset + ipLength),
            srcPort, dstPort, dns, host, qtype, ipVersion
        )
    }

    /** 读 DNS 报文第一个问题段的域名和类型。 */
    fun parseQuestion(dns: ByteArray): Pair<String, Int>? {
        if (dns.size < 12) return null
        val qdCount = u16(dns, 4)
        if (qdCount < 1) return null
        var pos = 12
        // 每条查询都走这里：域名直接逐字节拼进一个 StringBuilder，
        // 不再每段标签一个 String 加一份列表再 join。非 ASCII 字节
        // 与原 US_ASCII 解码同口径换成替代字符，语义不变
        val host = StringBuilder()
        var labelCount = 0
        while (pos < dns.size) {
            val len = dns[pos].toInt() and 0xFF
            if (len == 0) {
                pos++
                break
            }
            if (len and 0xC0 == 0xC0) return null // 查询里不该有压缩指针
            if (pos + 1 + len > dns.size) return null
            if (labelCount > 0) host.append('.')
            for (i in pos + 1 until pos + 1 + len) {
                val byte = dns[i].toInt() and 0xFF
                host.append(if (byte < 128) byte.toChar() else '�')
            }
            labelCount++
            pos += 1 + len
        }
        if (labelCount == 0 || pos + 4 > dns.size) return null
        val qtype = u16(dns, pos)
        return host.toString() to qtype
    }

    /**
     * 应答是不是在回这条查询：事务 ID 对上且 QR=1。
     * 上游 socket 可能收到迟到/串话的包，不校验会把别家的答案回给系统。
     */
    fun isResponseFor(queryDns: ByteArray, responseDns: ByteArray): Boolean {
        if (queryDns.size < 12 || responseDns.size < 12) return false
        if (queryDns[0] != responseDns[0] || queryDns[1] != responseDns[1]) return false
        return responseDns[2].toInt() and 0x80 != 0 // QR
    }

    /**
     * 应答是否被截断（TC=1）：答案太长 UDP 装不下。
     * 截断包不直接回给系统：由通道自己改走 TCP 向上游重问拿完整
     * 答案，省掉系统再连一次通道 TCP 的往返。
     */
    fun isTruncated(responseDns: ByteArray): Boolean =
        responseDns.size >= 12 && responseDns[2].toInt() and 0x02 != 0

    /**
     * 只有头的失败应答：TCP 查询上游全失败回 SERVFAIL 让对方立刻
     * 知道，不挂着等超时；报文连问题段都解析不了回 FORMERR，
     * 问题段形态不可信就不回显它。
     */
    fun headerOnlyResponse(queryDns: ByteArray, rcode: Int): ByteArray {
        val out = ByteArray(12)
        if (queryDns.size >= 2) {
            out[0] = queryDns[0]
            out[1] = queryDns[1]
        }
        out[2] = 0x81.toByte()
        out[3] = (0x80 or rcode).toByte()
        return out
    }

    /** 造一个 NXDOMAIN 应答，广告域名直接告诉它不存在。 */
    fun nxDomainResponse(queryDns: ByteArray): ByteArray = emptyResponse(queryDns, 3)

    /**
     * 造一个 NODATA 应答：域名在、这类记录没有。
     * 直连域名的 HTTPS/SVCB 查询回这个，浏览器就退回用 A 记录，
     * Watt 优选的 IP 才算数；回 NXDOMAIN 会被当域名不存在，连 A 一起拖死。
     */
    fun noDataResponse(queryDns: ByteArray): ByteArray = emptyResponse(queryDns, 0)

    private fun emptyResponse(queryDns: ByteArray, rcode: Int): ByteArray {
        // 保留事务 ID 和问题段，改标志位为应答，答案数清零
        val questionEnd = questionEndOffset(queryDns)
        val out = ByteArray(questionEnd)
        System.arraycopy(queryDns, 0, out, 0, questionEnd)
        out[2] = 0x81.toByte()
        out[3] = (0x80 or rcode).toByte() // QR=1 RD=1 RA=1
        out[6] = 0; out[7] = 0 // ANCOUNT
        out[8] = 0; out[9] = 0 // NSCOUNT
        out[10] = 0; out[11] = 0 // ARCOUNT
        return out
    }

    /** 拼一个标准 DNS 查询，供选路向多家 DNS 问候选 IP。 */
    fun buildQuery(host: String, qtype: Int, id: Int): ByteArray {
        val labels = host.trim().trimEnd('.').split('.').filter { it.isNotEmpty() }
        var size = 12 + 1 + 4
        for (label in labels) size += 1 + label.length
        val out = ByteArray(size)
        out[0] = (id shr 8).toByte()
        out[1] = id.toByte()
        out[2] = 0x01 // RD=1
        out[5] = 1 // QDCOUNT=1
        var pos = 12
        for (label in labels) {
            out[pos++] = label.length.toByte()
            for (ch in label) out[pos++] = ch.code.toByte()
        }
        out[pos++] = 0
        out[pos++] = (qtype shr 8).toByte()
        out[pos++] = qtype.toByte()
        out[pos++] = 0
        out[pos] = 1 // QCLASS=IN
        return out
    }

    /**
     * 读应答里的 A / AAAA 地址，抓包展示和选路候选共用。
     * 处理域名压缩指针；解析不动就返回已读到的部分，不抛异常。
     */
    fun parseAnswers(dns: ByteArray): List<String> {
        if (dns.size < 12) return emptyList()
        val qdCount = u16(dns, 4)
        val anCount = u16(dns, 6)
        var pos = 12
        repeat(qdCount) {
            pos = skipName(dns, pos) ?: return emptyList()
            if (pos + 4 > dns.size) return emptyList()
            pos += 4
        }
        val addresses = mutableListOf<String>()
        repeat(anCount) {
            pos = skipName(dns, pos) ?: return addresses
            if (pos + 10 > dns.size) return addresses
            val type = u16(dns, pos)
            val rdLength = u16(dns, pos + 8)
            val rdata = pos + 10
            if (rdata + rdLength > dns.size) return addresses
            when {
                type == 1 && rdLength == 4 -> addresses.add(
                    (0..3).joinToString(".") { (dns[rdata + it].toInt() and 0xFF).toString() }
                )
                type == 28 && rdLength == 16 -> addresses.add(
                    (0 until 8).joinToString(":") { i ->
                        u16(dns, rdata + i * 2).toString(16)
                    }
                )
            }
            pos = rdata + rdLength
        }
        return addresses
    }

    /**
     * 读应答答案段里的改道链：每条记录的属主名，加上 CNAME/DNAME
     * 与 HTTPS/SVCB（AliasMode 和 ServiceMode 都算）的目标名。
     * 第一方子域改道到广告/追踪域（CNAME cloaking、SVCB 别名）时
     * 查询名本身不在拦截表里，只查查询名就会漏；调用方拿链上每个
     * 名字再过一遍拦截判定。解析不动返回已读到的部分，不抛异常；
     * 压缩指针成环/越界直接停，不会被恶意应答挂死。
     */
    fun parseCnameChain(dns: ByteArray): List<String> {
        if (dns.size < 12) return emptyList()
        val qdCount = u16(dns, 4)
        val anCount = u16(dns, 6)
        var pos = 12
        repeat(qdCount) {
            pos = skipName(dns, pos) ?: return emptyList()
            if (pos + 4 > dns.size) return emptyList()
            pos += 4
        }
        if (anCount == 0) return emptyList()
        // 每条转发/缓存应答都要过这里：插入时就去重（链上名字
        // 通常一两个，线性查比 distinct() 每次造集合便宜），
        // 顺序与 distinct 一致，都是第一次出现的次序。封顶按
        // 去重后的条数算：几十条同属主 A 记录不再把后面的
        // CNAME 跳挤出检查范围。
        val names = mutableListOf<String>()
        fun addName(name: String) {
            if (name.isNotEmpty() && name !in names) names.add(name)
        }
        repeat(anCount) {
            val (owner, afterOwner) = readName(dns, pos) ?: return names
            addName(owner)
            pos = afterOwner
            if (pos + 10 > dns.size) return names
            val type = u16(dns, pos)
            val rdLength = u16(dns, pos + 8)
            val rdata = pos + 10
            if (rdata + rdLength > dns.size) return names
            if (type == 5 || type == 39) { // CNAME / DNAME，rdata 是目标名
                readName(dns, rdata)?.first?.let(::addName)
            } else if ((type == 64 || type == 65) && rdLength >= 3) {
                // SVCB / HTTPS：rdata = 优先级(2) + 目标名 + 参数。
                // 目标名按 RFC 9460 不许压缩，只认 rdata 内的明文标签；
                // 目标是 "." 表示属主自己，读出来是空串，跳过。
                readPlainName(dns, rdata + 2, rdata + rdLength)?.let(::addName)
            }
            pos = rdata + rdLength
            if (names.size >= 32) return names
        }
        return names
    }

    /**
     * 读一个域名（认压缩指针），返回小写域名和它在原位置占的字节后
     * 的偏移。指针跳转限次且不许跳回已访偏移，成环返回 null。
     */
    private fun readName(dns: ByteArray, start: Int): Pair<String, Int>? {
        // 逐字节直拼小写域名：原先每段标签各造一个 String 再
        // join+lowercase，应答里几条记录的属主名（多半是指回
        // 查询名的压缩指针）每条都付一遍。非 ASCII 字节按
        // US_ASCII 解码的旧口径换成替代字符，判定结果不变。
        val out = StringBuilder()
        var pos = start
        var next: Int? = null
        // 已访偏移防指针成环/指回已读标签拼出假长名。位置数
        // 就是标签数+跳转数，通常个位数，小数组线性查够了，
        // 不为每条记录造一个 HashSet。
        var visited = IntArray(8)
        var visitedCount = 0
        var jumps = 0
        while (pos < dns.size) {
            for (i in 0 until visitedCount) {
                if (visited[i] == pos) return null
            }
            if (visitedCount == visited.size) {
                visited = visited.copyOf(visited.size * 2)
            }
            visited[visitedCount++] = pos
            val len = dns[pos].toInt() and 0xFF
            when {
                len == 0 -> return out.toString() to (next ?: pos + 1)
                len and 0xC0 == 0xC0 -> {
                    if (pos + 2 > dns.size || ++jumps > 16) return null
                    if (next == null) next = pos + 2
                    pos = ((len and 0x3F) shl 8) or (dns[pos + 1].toInt() and 0xFF)
                }
                len and 0xC0 != 0 -> return null // 0x40/0x80 开头不是合法标签
                else -> {
                    if (pos + 1 + len > dns.size) return null
                    appendLabel(out, dns, pos + 1, len)
                    pos += 1 + len
                }
            }
        }
        return null
    }

    /** 把一段标签字节小写拼进 [out]，标签之间补点。 */
    private fun appendLabel(out: StringBuilder, dns: ByteArray, offset: Int, len: Int) {
        if (out.isNotEmpty()) out.append('.')
        for (i in offset until offset + len) {
            val b = dns[i].toInt() and 0xFF
            out.append(
                when {
                    b in 'A'.code..'Z'.code -> (b + 32).toChar()
                    b < 128 -> b.toChar()
                    else -> '�'
                }
            )
        }
    }

    /**
     * 读 [start, end) 内的明文域名（不认压缩指针，SVCB 目标名专用）。
     * 越界、标签超长、指针字节一律返回 null，不拿包外字节凑名字。
     */
    private fun readPlainName(dns: ByteArray, start: Int, end: Int): String? {
        if (start < 0 || end > dns.size || start >= end) return null
        val out = StringBuilder()
        var pos = start
        while (pos < end) {
            val len = dns[pos].toInt() and 0xFF
            if (len == 0) return out.toString()
            if (len > 63 || pos + 1 + len > end) return null
            appendLabel(out, dns, pos + 1, len)
            pos += 1 + len
            if (pos - start > 255) return null
        }
        return null
    }

    /** 跳过一个域名（标签序列或压缩指针），返回其后偏移，越界返回 null。 */
    private fun skipName(dns: ByteArray, start: Int): Int? {
        var pos = start
        while (pos < dns.size) {
            val len = dns[pos].toInt() and 0xFF
            when {
                len == 0 -> return pos + 1
                len and 0xC0 == 0xC0 -> return if (pos + 2 <= dns.size) pos + 2 else null
                else -> pos += 1 + len
            }
        }
        return null
    }

    /**
     * 用优选 IP 直接应答 A 查询，TTL 60 秒。
     * 只给选路缓存命中的直连域名用；IP 不合法返回 null，调用方回退转发。
     */
    fun aRecordResponse(queryDns: ByteArray, ip: String, ttlSeconds: Int = 60): ByteArray? {
        val octets = ip.split('.').map { it.toIntOrNull() ?: return null }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return null
        val questionEnd = questionEndOffset(queryDns)
        if (questionEnd >= queryDns.size && queryDns.size < 12) return null
        val out = ByteArray(questionEnd + 16)
        System.arraycopy(queryDns, 0, out, 0, questionEnd)
        out[2] = 0x81.toByte()
        out[3] = 0x80.toByte() // QR=1 RD=1 RA=1 RCODE=0
        out[6] = 0; out[7] = 1 // ANCOUNT=1
        out[8] = 0; out[9] = 0 // NSCOUNT
        out[10] = 0; out[11] = 0 // ARCOUNT
        var pos = questionEnd
        out[pos++] = 0xC0.toByte(); out[pos++] = 0x0C // 指向问题段域名
        out[pos++] = 0; out[pos++] = 1 // TYPE=A
        out[pos++] = 0; out[pos++] = 1 // CLASS=IN
        out[pos++] = (ttlSeconds shr 24).toByte()
        out[pos++] = (ttlSeconds shr 16).toByte()
        out[pos++] = (ttlSeconds shr 8).toByte()
        out[pos++] = ttlSeconds.toByte()
        out[pos++] = 0; out[pos++] = 4 // RDLENGTH
        for (octet in octets) out[pos++] = octet.toByte()
        return out
    }

    private fun questionEndOffset(dns: ByteArray): Int {
        var pos = 12
        while (pos < dns.size) {
            val len = dns[pos].toInt() and 0xFF
            pos++
            if (len == 0) break
            pos += len
        }
        return (pos + 4).coerceAtMost(dns.size)
    }

    /** 把 DNS 应答包回 IP/UDP，源目互换，版本与查询一致。 */
    fun wrapResponse(query: Query, dnsResponse: ByteArray): ByteArray =
        if (query.ipVersion == 6) wrapResponseV6(query, dnsResponse)
        else wrapResponseV4(query, dnsResponse)

    private fun wrapResponseV4(query: Query, dnsResponse: ByteArray): ByteArray {
        val totalLength = 20 + 8 + dnsResponse.size
        val packet = ByteArray(totalLength)
        packet[0] = 0x45
        packet[2] = (totalLength shr 8).toByte()
        packet[3] = totalLength.toByte()
        packet[8] = 64 // TTL
        packet[9] = 17 // UDP
        System.arraycopy(query.dstIp, 0, packet, 12, 4)
        System.arraycopy(query.srcIp, 0, packet, 16, 4)
        val checksum = checksum(packet, 0, 20)
        packet[10] = (checksum shr 8).toByte()
        packet[11] = checksum.toByte()
        writeUdp(packet, 20, query, dnsResponse)
        // IPv4 的 UDP 校验和允许填 0，保持不算
        return packet
    }

    private fun wrapResponseV6(query: Query, dnsResponse: ByteArray): ByteArray {
        val udpLength = 8 + dnsResponse.size
        val packet = ByteArray(40 + udpLength)
        packet[0] = 0x60 // 版本 6，流量类别/流标签 0
        packet[4] = (udpLength shr 8).toByte()
        packet[5] = udpLength.toByte()
        packet[6] = 17 // 下一头 UDP
        packet[7] = 64 // 跳数限制
        System.arraycopy(query.dstIp, 0, packet, 8, 16)
        System.arraycopy(query.srcIp, 0, packet, 24, 16)
        writeUdp(packet, 40, query, dnsResponse)
        // IPv6 的 UDP 校验和必填，填 0 会被系统直接丢掉
        val sum = udpChecksumV6(query.dstIp, query.srcIp, packet, 40, udpLength)
        packet[46] = (sum shr 8).toByte()
        packet[47] = sum.toByte()
        return packet
    }

    private fun writeUdp(
        packet: ByteArray,
        udpStart: Int,
        query: Query,
        dnsResponse: ByteArray
    ) {
        packet[udpStart] = (query.dstPort shr 8).toByte()
        packet[udpStart + 1] = query.dstPort.toByte()
        packet[udpStart + 2] = (query.srcPort shr 8).toByte()
        packet[udpStart + 3] = query.srcPort.toByte()
        val udpLength = 8 + dnsResponse.size
        packet[udpStart + 4] = (udpLength shr 8).toByte()
        packet[udpStart + 5] = udpLength.toByte()
        System.arraycopy(dnsResponse, 0, packet, udpStart + 8, dnsResponse.size)
    }

    /** IPv6 UDP 校验和：伪头（源/目地址+UDP 长度+下一头）+ UDP 段。 */
    private fun udpChecksumV6(
        srcIp: ByteArray,
        dstIp: ByteArray,
        packet: ByteArray,
        udpStart: Int,
        udpLength: Int
    ): Int {
        var sum = 0L
        for (i in 0 until 16 step 2) {
            sum += u16(srcIp, i)
            sum += u16(dstIp, i)
        }
        sum += udpLength
        sum += 17
        var i = udpStart
        val end = udpStart + udpLength
        while (i + 1 < end) {
            sum += u16(packet, i)
            i += 2
        }
        if (i < end) sum += (packet[i].toInt() and 0xFF) shl 8 // 奇数尾字节补 0
        while (sum shr 16 != 0L) {
            sum = (sum and 0xFFFF) + (sum shr 16)
        }
        val result = sum.inv().toInt() and 0xFFFF
        // 算出 0 时按 RFC 768 发 0xFFFF，0 本身表示没校验和
        return if (result == 0) 0xFFFF else result
    }

    private fun checksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0
        var i = offset
        while (i < offset + length - 1) {
            sum += u16(data, i)
            i += 2
        }
        while (sum shr 16 != 0) {
            sum = (sum and 0xFFFF) + (sum shr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
}
