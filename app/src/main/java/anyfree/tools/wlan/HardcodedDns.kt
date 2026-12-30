package anyfree.tools.wlan

import anyfree.tools.core.SingBoxConfig

/**
 * 直连模式堵写死解析入口：应用不查系统 DNS、直接拿 IP 问
 * 公共 DNS / DoH / HTTPDNS，广告域名就绕过本地通道，
 * 拦截和抓包都看不见（全开模式靠 sing-box 路由 reject 断，
 * 直连模式原来断不了）。
 *
 * 做法：把这些已知服务 IP 也路由进本地通道。UDP 53 查询
 * 照常走拦截管线应答（源地址换回它问的那个 IP，应用无感）；
 * TCP（DoH 443 / DoT 853 / HTTPDNS 80·443）回 RST 让它立刻
 * 失败、按规范降级回系统 DNS，而不是把包丢进黑洞等超时；
 * UDP 非 53（DoQ / DoH3）回 ICMP 端口不可达，同样快速失败。
 *
 * 名单与全开模式共用 core 的两份（httpDnsCidrs / dohCidrs），
 * 只收各家公开的服务地址。仅广告拦截开着时路由这些 IP：
 * 关了拦截就不该顺手断掉别人的解析服务。
 */
object HardcodedDns {

    /** 要路由进本地通道的服务 IP（不带前缀长度），去重保序。 */
    fun routeAddresses(): List<String> =
        (SingBoxConfig.httpDnsCidrs + SingBoxConfig.dohCidrs)
            .map { it.substringBefore('/') }
            .distinct()

    /**
     * 进通道的非 DNS 查询包该回什么：TCP 回 RST，UDP 非 53 回
     * ICMP 端口不可达，其余（UDP 53、ICMP、分片、形态不对）回
     * null 直接丢。UDP 53 由 DnsPacket 走拦截管线，这里不碰。
     */
    fun rejectResponse(packet: ByteArray, length: Int): ByteArray? {
        if (length < 20 || length > packet.size) return null
        return when ((packet[0].toInt() shr 4) and 0x0F) {
            4 -> rejectV4(packet, length)
            6 -> rejectV6(packet, length)
            else -> null
        }
    }

    private fun rejectV4(packet: ByteArray, length: Int): ByteArray? {
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl) return null
        val flagsAndOffset = u16(packet, 6)
        if (flagsAndOffset and 0x2000 != 0 || flagsAndOffset and 0x1FFF != 0) return null
        val totalLength = u16(packet, 2)
        val packetEnd = if (totalLength in ihl..length) totalLength else length
        val srcIp = packet.copyOfRange(12, 16)
        val dstIp = packet.copyOfRange(16, 20)
        return when (packet[9].toInt() and 0xFF) {
            6 -> tcpReset(packet, ihl, packetEnd, srcIp, dstIp, ipVersion = 4)
            17 -> {
                if (packetEnd < ihl + 8 || u16(packet, ihl + 2) == 53) null
                else icmpUnreachableV4(packet, ihl, packetEnd, srcIp, dstIp)
            }
            else -> null
        }
    }

    private fun rejectV6(packet: ByteArray, length: Int): ByteArray? {
        if (length < 40) return null
        // 带扩展头的不认，和 DnsPacket 同一口径
        val nextHeader = packet[6].toInt() and 0xFF
        val payloadLength = u16(packet, 4)
        val packetEnd = if (payloadLength > 0) {
            (40 + payloadLength).coerceAtMost(length)
        } else {
            length
        }
        if (packetEnd < 40) return null
        val srcIp = packet.copyOfRange(8, 24)
        val dstIp = packet.copyOfRange(24, 40)
        return when (nextHeader) {
            6 -> tcpReset(packet, 40, packetEnd, srcIp, dstIp, ipVersion = 6)
            17 -> {
                if (packetEnd < 48 || u16(packet, 42) == 53) null
                else icmpUnreachableV6(packet, packetEnd, srcIp, dstIp)
            }
            else -> null
        }
    }

    /**
     * 造 TCP RST：对端立刻知道连不上、降级回系统 DNS。
     * 序号按 RFC 793：带 ACK 的包回 RST 且序号取其确认号；
     * 不带 ACK 的回 RST+ACK，确认号覆盖其序号+数据（SYN/FIN 各占一）。
     */
    private fun tcpReset(
        packet: ByteArray,
        tcpStart: Int,
        packetEnd: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
        ipVersion: Int
    ): ByteArray? {
        if (packetEnd < tcpStart + 20) return null
        val dataOffset = ((packet[tcpStart + 12].toInt() shr 4) and 0x0F) * 4
        if (dataOffset < 20 || tcpStart + dataOffset > packetEnd) return null
        val flags = packet[tcpStart + 13].toInt() and 0xFF
        if (flags and 0x04 != 0) return null // 对方已经 RST，不回话防乒乓
        val seq = u32(packet, tcpStart + 4)
        val ack = u32(packet, tcpStart + 8)
        val payloadLength = packetEnd - (tcpStart + dataOffset)
        val resetSeq: Long
        val resetAck: Long
        val resetFlags: Int
        if (flags and 0x10 != 0) { // ACK
            resetSeq = ack
            resetAck = 0
            resetFlags = 0x04
        } else {
            resetSeq = 0
            var covered = seq + payloadLength
            if (flags and 0x02 != 0) covered++ // SYN
            if (flags and 0x01 != 0) covered++ // FIN
            resetAck = covered and 0xFFFFFFFFL
            resetFlags = 0x14 // RST+ACK
        }
        val ipHeaderLength = if (ipVersion == 6) 40 else 20
        val out = ByteArray(ipHeaderLength + 20)
        writeIpHeader(out, ipVersion, protocol = 6, payloadLength = 20, dstIp, srcIp)
        val tcp = ipHeaderLength
        putU16(out, tcp, u16(packet, tcpStart + 2))     // 源端口=它问的端口
        putU16(out, tcp + 2, u16(packet, tcpStart))     // 目的端口=它的源端口
        putU32(out, tcp + 4, resetSeq)
        putU32(out, tcp + 8, resetAck)
        out[tcp + 12] = 0x50 // 数据偏移 5，无选项
        out[tcp + 13] = resetFlags.toByte()
        // 窗口 0，校验和最后算（伪头含源目地址）
        val sum = transportChecksum(dstIp, srcIp, protocol = 6, out, tcp, 20)
        putU16(out, tcp + 16, sum)
        return out
    }

    /** ICMPv4 端口不可达（3/3），带回原 IP 头+前 8 字节让系统对上连接。 */
    private fun icmpUnreachableV4(
        packet: ByteArray,
        ihl: Int,
        packetEnd: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ): ByteArray {
        val quoted = minOf(ihl + 8, packetEnd)
        val icmpLength = 8 + quoted
        val out = ByteArray(20 + icmpLength)
        writeIpHeader(out, 4, protocol = 1, payloadLength = icmpLength, dstIp, srcIp)
        out[20] = 3 // 目的不可达
        out[21] = 3 // 端口不可达
        System.arraycopy(packet, 0, out, 28, quoted)
        putU16(out, 22, checksum(out, 20, icmpLength))
        return out
    }

    /** ICMPv6 端口不可达（1/4），带回原包前段，校验和含伪头。 */
    private fun icmpUnreachableV6(
        packet: ByteArray,
        packetEnd: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ): ByteArray {
        // RFC 4443：尽量多带原包，但整包不超 1280
        val quoted = minOf(packetEnd, 1280 - 40 - 8)
        val icmpLength = 8 + quoted
        val out = ByteArray(40 + icmpLength)
        writeIpHeader(out, 6, protocol = 58, payloadLength = icmpLength, dstIp, srcIp)
        out[40] = 1 // 目的不可达
        out[41] = 4 // 端口不可达
        System.arraycopy(packet, 0, out, 48, quoted)
        putU16(out, 42, transportChecksum(dstIp, srcIp, protocol = 58, out, 40, icmpLength))
        return out
    }

    /** 写应答 IP 头：源=它问的地址，目=它的地址。 */
    private fun writeIpHeader(
        out: ByteArray,
        ipVersion: Int,
        protocol: Int,
        payloadLength: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ) {
        if (ipVersion == 6) {
            out[0] = 0x60
            putU16(out, 4, payloadLength)
            out[6] = protocol.toByte()
            out[7] = 64
            System.arraycopy(srcIp, 0, out, 8, 16)
            System.arraycopy(dstIp, 0, out, 24, 16)
        } else {
            val totalLength = 20 + payloadLength
            out[0] = 0x45
            putU16(out, 2, totalLength)
            out[8] = 64
            out[9] = protocol.toByte()
            System.arraycopy(srcIp, 0, out, 12, 4)
            System.arraycopy(dstIp, 0, out, 16, 4)
            putU16(out, 10, checksum(out, 0, 20))
        }
    }

    /** TCP/ICMPv6 校验和：伪头（源+目+长度+协议）+ 报文段，奇数尾补 0。 */
    private fun transportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        protocol: Int,
        segment: ByteArray,
        offset: Int,
        length: Int
    ): Int {
        var sum = 0L
        for (i in srcIp.indices step 2) sum += u16(srcIp, i)
        for (i in dstIp.indices step 2) sum += u16(dstIp, i)
        sum += length
        sum += protocol
        sum += segmentSum(segment, offset, length)
        return fold(sum)
    }

    private fun checksum(data: ByteArray, offset: Int, length: Int): Int =
        fold(segmentSum(data, offset, length))

    private fun segmentSum(data: ByteArray, offset: Int, length: Int): Long {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += u16(data, i)
            i += 2
        }
        if (i < end) sum += (data[i].toInt() and 0xFF) shl 8
        return sum
    }

    private fun fold(sumIn: Long): Int {
        var sum = sumIn
        while (sum shr 16 != 0L) {
            sum = (sum and 0xFFFF) + (sum shr 16)
        }
        return sum.inv().toInt() and 0xFFFF
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun u32(data: ByteArray, offset: Int): Long =
        (u16(data, offset).toLong() shl 16) or u16(data, offset + 2).toLong()

    private fun putU16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value shr 8).toByte()
        data[offset + 1] = value.toByte()
    }

    private fun putU32(data: ByteArray, offset: Int, value: Long) {
        putU16(data, offset, ((value shr 16) and 0xFFFF).toInt())
        putU16(data, offset + 2, (value and 0xFFFF).toInt())
    }
}
