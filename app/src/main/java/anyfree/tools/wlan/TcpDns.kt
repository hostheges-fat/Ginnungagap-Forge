package anyfree.tools.wlan

/**
 * 直连通道的 DNS over TCP 服务端：只服务 53 端口这一件事。
 *
 * 以前本地通道只认 UDP：系统解析器拿到截断应答改走 TCP、或应用
 * 写死用 TCP 问公共 DNS 时，SYN 进通道只会吃 RST，查询直接失败，
 * 拦截和抓包也看不见。现在 TCP 53 与 UDP 走同一条管线（拦截、
 * 直连优选、缓存、抓包全一样），应答按长度前缀分段回。
 *
 * 这是 TUN 里手写的最小 TCP：只处理一条连接的 SYN/数据/FIN/RST、
 * 乱序与重传去重、重复 ACK 触发重发。通道是本机回环性质的，
 * 不做拥塞控制；窗口按接收缓冲如实报，收发缓冲与待答查询都有
 * 上限：已发未确认堆过线就先不接新查询（背压，等 ACK 腾地方），
 * 堆到硬上限直接 RST，形态不对（长度前缀离谱）同样 RST，
 * 不留半死连接。
 */
object TcpDns {

    data class Segment(
        val ipVersion: Int,
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val srcPort: Int,
        val dstPort: Int,
        val seq: Long,
        val ack: Long,
        val flags: Int,
        val payload: ByteArray
    ) {
        val syn: Boolean get() = flags and 0x02 != 0
        val ackFlag: Boolean get() = flags and 0x10 != 0
        val fin: Boolean get() = flags and 0x01 != 0
        val rst: Boolean get() = flags and 0x04 != 0

        /**
         * 会话键：四元组。地址字节转十六进制，v4/v6 不会撞。
         * 查表拼：原逐字节 "%02x".format 每字节造一份 Formatter，
         * 读线程每段都付。键形与原先一字不差。
         */
        val key: String
            get() {
                val out = StringBuilder(16 + (srcIp.size + dstIp.size) * 2)
                out.append(ipVersion).append(':')
                appendHex(out, srcIp)
                out.append(':').append(srcPort).append(':')
                appendHex(out, dstIp)
                out.append(':').append(dstPort)
                return out.toString()
            }
    }

    /** 解析一个 IP 包，是 TCP 段就返回，否则 null。分片/扩展头不认。 */
    fun parse(packet: ByteArray, length: Int): Segment? {
        if (length < 20 || length > packet.size) return null
        return when ((packet[0].toInt() shr 4) and 0x0F) {
            4 -> parseV4(packet, length)
            6 -> parseV6(packet, length)
            else -> null
        }
    }

    private fun parseV4(packet: ByteArray, length: Int): Segment? {
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl + 20) return null
        val flagsAndOffset = u16(packet, 6)
        if (flagsAndOffset and 0x2000 != 0 || flagsAndOffset and 0x1FFF != 0) return null
        if (packet[9].toInt() and 0xFF != 6) return null // 只处理 TCP
        val totalLength = u16(packet, 2)
        val packetEnd = if (totalLength in (ihl + 20)..length) totalLength else length
        return parseTcp(
            packet, ihl, packetEnd,
            packet.copyOfRange(12, 16), packet.copyOfRange(16, 20), ipVersion = 4
        )
    }

    private fun parseV6(packet: ByteArray, length: Int): Segment? {
        if (length < 60) return null
        if (packet[6].toInt() and 0xFF != 6) return null // 带扩展头不认
        val payloadLength = u16(packet, 4)
        val packetEnd = if (payloadLength > 0) {
            (40 + payloadLength).coerceAtMost(length)
        } else {
            length
        }
        if (packetEnd < 60) return null
        return parseTcp(
            packet, 40, packetEnd,
            packet.copyOfRange(8, 24), packet.copyOfRange(24, 40), ipVersion = 6
        )
    }

    private fun parseTcp(
        packet: ByteArray,
        tcpStart: Int,
        packetEnd: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
        ipVersion: Int
    ): Segment? {
        val dataOffset = ((packet[tcpStart + 12].toInt() shr 4) and 0x0F) * 4
        if (dataOffset < 20 || tcpStart + dataOffset > packetEnd) return null
        return Segment(
            ipVersion = ipVersion,
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = u16(packet, tcpStart),
            dstPort = u16(packet, tcpStart + 2),
            seq = u32(packet, tcpStart + 4),
            ack = u32(packet, tcpStart + 8),
            flags = packet[tcpStart + 13].toInt() and 0xFF,
            payload = packet.copyOfRange(tcpStart + dataOffset, packetEnd)
        )
    }

    private val HEX = "0123456789abcdef".toCharArray()

    private fun appendHex(out: StringBuilder, bytes: ByteArray) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(HEX[value shr 4]).append(HEX[value and 0x0F])
        }
    }

    internal fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    internal fun u32(data: ByteArray, offset: Int): Long =
        (u16(data, offset).toLong() shl 16) or u16(data, offset + 2).toLong()

    internal fun putU16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value shr 8).toByte()
        data[offset + 1] = value.toByte()
    }

    internal fun putU32(data: ByteArray, offset: Int, value: Long) {
        putU16(data, offset, ((value shr 16) and 0xFFFF).toInt())
        putU16(data, offset + 2, (value and 0xFFFF).toInt())
    }
}

/**
 * 一条 TCP DNS 连接的状态机。调用方（LocalVpnService）串行化访问：
 * 读线程喂段、工作线程回答案，都在同一把锁里调这里的方法，
 * 返回的包按顺序写回 TUN。queries 是新凑齐的完整 DNS 报文，
 * 调用方逐条走拦截管线，答案回来调 onResponse。
 */
class TcpDnsSession(
    private val first: TcpDns.Segment,
    serverIsn: Long,
    nowMs: Long,
    private val nextServerIsn: () -> Long = { serverIsn }
) {
    data class Result(
        val packets: List<ByteArray> = emptyList(),
        val queries: List<ByteArray> = emptyList(),
        /** queries 是哪一代连接问的，答案回来凭它对账。 */
        val generation: Long = 0
    )

    val key: String = first.key
    var lastActiveMs: Long = nowMs
        private set
    var closed: Boolean = false
        private set

    /**
     * 连接代次：同四元组换 ISN 顶替时递增。旧连接还在管线里
     * 的查询答案回来时凭代次认出来丢掉，不许灌进新连接——
     * 新连接问的可能是另一个域名，灌进去就是错答。
     * 工作线程要读，volatile。
     */
    @Volatile
    var connectionGeneration: Long = 0
        private set

    private var clientIsn: Long = -1
    private var clientNext: Long = 0 // 下一个期望收到的客户端序号
    private var serverIsn: Long = serverIsn and 0xFFFFFFFFL
    private var serverNext: Long = (this.serverIsn + 1) and 0xFFFFFFFFL // SYN 占一
    private var established = false
    private var clientFin = false
    private var serverFinSent = false
    private var pending = 0 // 已交给管线、答案还没回来的查询数
    private var recvBuffer = ByteArray(0)
    private var sentBytes = ByteArray(0) // 已发未确认的数据（不含 SYN/FIN）
    private var sentBase: Long = serverNext // sentBytes[0] 的序号
    private var lastClientAck: Long = -1
    private var dupAckCount = 0

    fun onSegment(seg: TcpDns.Segment, nowMs: Long): Result =
        onSegmentInternal(seg, nowMs).copy(generation = connectionGeneration)

    private fun onSegmentInternal(seg: TcpDns.Segment, nowMs: Long): Result {
        lastActiveMs = nowMs
        if (closed) return Result()
        if (seg.rst) {
            closed = true
            return Result()
        }
        if (seg.syn && !seg.ackFlag) {
            // 已建立后同 ISN 的裸 SYN 是重传交叉或伪造：回挑战
            // ACK 说明连接还活着，不许把 clientNext 倒回去、
            // 把已收数据和待答状态搅乱
            if (established && seg.seq == clientIsn) {
                return Result(
                    packets = listOf(buildPacket(0x10, serverNext, clientNext))
                )
            }
            // 首个 SYN 或重传的 SYN：同一 ISN 就重发 SYN-ACK；
            // 同四元组换了 ISN 是新连接顶替旧的，状态从头来
            if (clientIsn != -1L && seg.seq != clientIsn) resetForNewConnection()
            clientIsn = seg.seq
            clientNext = (seg.seq + 1) and 0xFFFFFFFFL
            established = false
            return Result(packets = listOf(buildPacket(0x12, serverIsn, clientNext, mss = true)))
        }
        if (clientIsn == -1L) return Result() // 没握手的数据不认，调用方回 RST
        if (!seg.ackFlag) return Result()

        val packets = mutableListOf<ByteArray>()
        // 确认号处理：推进已确认范围、剪掉已确认的发送缓冲；
        // 重复 ACK 三次说明中间丢了段，重发它等的那一段
        if (seqDiff(seg.ack, serverNext) <= 0 && seqDiff(seg.ack, sentBase) >= 0) {
            if (seg.ack == lastClientAck && seg.payload.isEmpty() && !seg.fin) {
                dupAckCount++
                if (dupAckCount >= 3) {
                    dupAckCount = 0
                    retransmitFrom(seg.ack)?.let { packets.add(it) }
                }
            } else {
                dupAckCount = 0
                pruneSent(seg.ack)
            }
            lastClientAck = seg.ack
        }
        if (seqDiff(seg.ack, serverIsn) > 0) established = true
        if (serverFinSent && seg.ack == serverNext) {
            closed = true // 对方确认了我们的 FIN，连接收尾
            return Result(packets = packets)
        }
        if (!established) return Result(packets = packets)

        var needAck = false
        if (seg.payload.isNotEmpty() && !clientFin) {
            val offset = seqDiff(seg.seq, clientNext)
            when {
                offset == 0 -> {
                    appendRecv(seg.payload)
                    clientNext = (clientNext + seg.payload.size) and 0xFFFFFFFFL
                    needAck = true
                }
                offset < 0 && -offset < seg.payload.size -> {
                    // 重传与新数据拼在一起：只收没收过的后半截
                    val fresh = seg.payload.copyOfRange(-offset, seg.payload.size)
                    appendRecv(fresh)
                    clientNext = (clientNext + fresh.size) and 0xFFFFFFFFL
                    needAck = true
                }
                offset > 0 -> needAck = true // 有缺口：回当前确认号催它重传
                else -> needAck = true // 整段都是重传：再确认一次
            }
            if (recvBuffer.size > MAX_RECV_BYTES) {
                closed = true
                packets.add(buildPacket(0x04, serverNext, 0))
                return Result(packets = packets)
            }
        }
        if (seg.fin) {
            val finSeq = (seg.seq + seg.payload.size) and 0xFFFFFFFFL
            if (finSeq == clientNext && !clientFin) {
                clientFin = true
                clientNext = (clientNext + 1) and 0xFFFFFFFFL
            }
            needAck = true
        }

        val queries = extractQueries()
        if (queries == null) {
            // 长度前缀离谱：这不是 DNS over TCP，断掉不猜
            closed = true
            packets.add(buildPacket(0x04, serverNext, 0))
            return Result(packets = packets)
        }
        pending += queries.size
        if (needAck) packets.add(buildPacket(0x10, serverNext, clientNext))
        maybeSendFin(packets)
        return Result(packets = packets, queries = queries)
    }

    /**
     * 一条查询的答案回来了：加长度前缀分段发；对方已 FIN 且
     * 答完就收尾。generation 不是当前代次说明问它的连接已被
     * 同四元组新连接顶替，答案直接丢：不扣新连接的待答数、
     * 不往新连接的字节流里灌旧答案。
     */
    fun onResponse(dnsPayload: ByteArray, nowMs: Long, generation: Long): Result {
        if (generation != connectionGeneration) {
            return Result(generation = connectionGeneration)
        }
        return onResponseInternal(dnsPayload, nowMs)
            .copy(generation = connectionGeneration)
    }

    private fun onResponseInternal(dnsPayload: ByteArray, nowMs: Long): Result {
        lastActiveMs = nowMs
        if (pending > 0) pending--
        if (closed) return Result()
        // 已发未确认堆到硬上限：对方不确认还一直问（或 32 条待答
        // 一起回来大答案），再堆就是无界吃内存。断掉让它重连，
        // 正常解析器确认及时，永远碰不到这条线。
        if (sentBytes.size + 2 + dnsPayload.size > MAX_SENT_BYTES) {
            closed = true
            recvBuffer = ByteArray(0)
            sentBytes = ByteArray(0)
            return Result(packets = listOf(buildPacket(0x04, serverNext, 0)))
        }
        val stream = ByteArray(2 + dnsPayload.size)
        TcpDns.putU16(stream, 0, dnsPayload.size)
        System.arraycopy(dnsPayload, 0, stream, 2, dnsPayload.size)
        val packets = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < stream.size) {
            val chunk = minOf(SEGMENT_BYTES, stream.size - offset)
            val last = offset + chunk == stream.size
            packets.add(
                buildPacket(
                    if (last) 0x18 else 0x10, // PSH+ACK / ACK
                    serverNext, clientNext,
                    payload = stream.copyOfRange(offset, offset + chunk)
                )
            )
            offset += chunk
            serverNext = (serverNext + chunk) and 0xFFFFFFFFL
        }
        sentBytes += stream
        // 待答腾出位置了：缓冲里排队的查询接着交出去
        val more = extractQueries().orEmpty()
        pending += more.size
        maybeSendFin(packets)
        return Result(packets = packets, queries = more)
    }

    private fun resetForNewConnection() {
        connectionGeneration++
        // 换新的服务端 ISN：旧连接迟到的段序号对不上新连接，
        // 客户端自己就会丢，不靠我们这一侧全拦住
        serverIsn = nextServerIsn() and 0xFFFFFFFFL
        serverNext = (serverIsn + 1) and 0xFFFFFFFFL
        clientFin = false
        serverFinSent = false
        pending = 0
        recvBuffer = ByteArray(0)
        sentBytes = ByteArray(0)
        sentBase = serverNext
        lastClientAck = -1
        dupAckCount = 0
    }

    private fun appendRecv(data: ByteArray) {
        recvBuffer += data
    }

    /**
     * 从接收缓冲凑完整报文；长度前缀不合法返回 null。
     * 待答满了、或已发未确认堆过线，就先留着不交：交出去只会
     * 让答案继续往发送缓冲堆。对方 ACK 腾出地方后 onSegment
     * 会再来这里取，接收窗口也随缓冲占用如实收窄。
     */
    private fun extractQueries(): List<ByteArray>? {
        val queries = mutableListOf<ByteArray>()
        while (recvBuffer.size >= 2 && pending + queries.size < MAX_PENDING &&
            sentBytes.size < MAX_UNACKED_BYTES
        ) {
            val length = TcpDns.u16(recvBuffer, 0)
            if (length < 12 || length > MAX_MESSAGE_BYTES) return null
            if (recvBuffer.size < 2 + length) break
            queries.add(recvBuffer.copyOfRange(2, 2 + length))
            recvBuffer = recvBuffer.copyOfRange(2 + length, recvBuffer.size)
        }
        return queries
    }

    private fun maybeSendFin(packets: MutableList<ByteArray>) {
        if (!clientFin || serverFinSent || pending > 0) return
        // 背压/待答满时完整查询还留在接收缓冲里没交出去：
        // 这时发 FIN 会把它的答案堵死，等 ACK 腾地方交完再收尾。
        // 缓冲里只剩凑不齐的半截（对方已 FIN，不会再补）不算。
        if (hasCompleteQueuedQuery()) return
        serverFinSent = true
        packets.add(buildPacket(0x11, serverNext, clientNext)) // FIN+ACK
        serverNext = (serverNext + 1) and 0xFFFFFFFFL
    }

    private fun hasCompleteQueuedQuery(): Boolean {
        if (recvBuffer.size < 2) return false
        val length = TcpDns.u16(recvBuffer, 0)
        return length in 12..MAX_MESSAGE_BYTES &&
            recvBuffer.size >= 2 + length
    }

    private fun pruneSent(ack: Long) {
        val confirmed = seqDiff(ack, sentBase)
        if (confirmed <= 0) return
        val drop = minOf(confirmed, sentBytes.size)
        if (drop > 0) {
            sentBytes = sentBytes.copyOfRange(drop, sentBytes.size)
            sentBase = (sentBase + drop) and 0xFFFFFFFFL
        }
    }

    private fun retransmitFrom(ack: Long): ByteArray? {
        val offset = seqDiff(ack, sentBase)
        if (offset in 0 until sentBytes.size) {
            val chunk = minOf(SEGMENT_BYTES, sentBytes.size - offset)
            return buildPacket(
                0x18, ack, clientNext,
                payload = sentBytes.copyOfRange(offset, offset + chunk)
            )
        }
        // 数据都确认了还重复 ACK，多半是 FIN 丢了
        if (serverFinSent && ack == (serverNext - 1) and 0xFFFFFFFFL) {
            return buildPacket(0x11, ack, clientNext)
        }
        return null
    }

    /** 序号差（a-b），按 32 位回绕取带符号结果。 */
    private fun seqDiff(a: Long, b: Long): Int {
        val diff = (a - b) and 0xFFFFFFFFL
        return if (diff >= 0x80000000L) (diff - 0x100000000L).toInt() else diff.toInt()
    }

    private fun buildPacket(
        flags: Int,
        seq: Long,
        ack: Long,
        payload: ByteArray = ByteArray(0),
        mss: Boolean = false
    ): ByteArray {
        val ipHeader = if (first.ipVersion == 6) 40 else 20
        val tcpHeader = if (mss) 24 else 20
        val out = ByteArray(ipHeader + tcpHeader + payload.size)
        // 应答 IP 头：源=它问的地址，目=它的地址
        if (first.ipVersion == 6) {
            out[0] = 0x60
            TcpDns.putU16(out, 4, tcpHeader + payload.size)
            out[6] = 6
            out[7] = 64
            System.arraycopy(first.dstIp, 0, out, 8, 16)
            System.arraycopy(first.srcIp, 0, out, 24, 16)
        } else {
            out[0] = 0x45
            TcpDns.putU16(out, 2, out.size)
            out[8] = 64
            out[9] = 6
            System.arraycopy(first.dstIp, 0, out, 12, 4)
            System.arraycopy(first.srcIp, 0, out, 16, 4)
            TcpDns.putU16(out, 10, checksum(out, 0, 20))
        }
        val tcp = ipHeader
        TcpDns.putU16(out, tcp, first.dstPort)
        TcpDns.putU16(out, tcp + 2, first.srcPort)
        TcpDns.putU32(out, tcp + 4, seq)
        TcpDns.putU32(out, tcp + 8, ack)
        out[tcp + 12] = ((tcpHeader / 4) shl 4).toByte()
        out[tcp + 13] = flags.toByte()
        // 窗口如实报：接收缓冲占多少就少报多少，满了对方自然停发
        TcpDns.putU16(out, tcp + 14, (65535 - recvBuffer.size).coerceAtLeast(0))
        if (mss) {
            out[tcp + 20] = 2 // MSS 选项
            out[tcp + 21] = 4
            TcpDns.putU16(out, tcp + 22, 1400)
        }
        System.arraycopy(payload, 0, out, tcp + tcpHeader, payload.size)
        val sum = transportChecksum(
            first.dstIp, first.srcIp, out, tcp, tcpHeader + payload.size
        )
        TcpDns.putU16(out, tcp + 16, sum)
        return out
    }

    /** TCP 校验和：伪头（源+目+长度+协议 6）+ 报文段，奇数尾补 0。 */
    private fun transportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        segment: ByteArray,
        offset: Int,
        length: Int
    ): Int {
        var sum = 0L
        for (i in srcIp.indices step 2) sum += TcpDns.u16(srcIp, i)
        for (i in dstIp.indices step 2) sum += TcpDns.u16(dstIp, i)
        sum += length
        sum += 6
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
            sum += TcpDns.u16(data, i)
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

    companion object {
        private const val SEGMENT_BYTES = 1200
        private const val MAX_MESSAGE_BYTES = 16384
        private const val MAX_RECV_BYTES = 65536
        private const val MAX_PENDING = 32

        /** 已发未确认过这条线就背压停接新查询，与接收窗口同量级。 */
        private const val MAX_UNACKED_BYTES = 65536

        /**
         * 已发未确认硬上限：待答 32 条一起回来、每条答案上万
         * 字节时背压拦不住已交出去的，堆过这条线 RST 断开。
         * 64 条会话全顶满也只有 16MB，不会拖死进程。
         */
        private const val MAX_SENT_BYTES = 262144
    }
}
