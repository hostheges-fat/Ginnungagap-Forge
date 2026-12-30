package anyfree.tools.wlan

import anyfree.tools.core.normalizeHostName

/**
 * 直连通道的 DNS 应答缓存：同一域名反复问（应用冷启动、切页、重连）
 * 不再每次等上游往返，命中直接应答，加载少一截等待、户外少发包。
 *
 * 规矩按 DNS 本身来，不自作主张：
 * - 只缓存带答案的正常应答，和带 SOA 的 NXDOMAIN/NODATA（否定缓存，
 *   时长取 SOA 的 TTL 与 minimum 较小者，RFC 2308）；
 *   SERVFAIL 之类错误不缓存，免得把一时故障钉住。
 * - 时长认应答里最小的答案 TTL，到期即弃；再封顶 10 分钟，
 *   长 TTL 的 CDN 节点变化不全信。命中时所有记录的 TTL 按已存
 *   时间递减，不把旧答案装成新的。
 * - 带 EDNS（附加段）或 CD 位的查询不进缓存：这类查询要的答案
 *   可能和普通查询不一样，混着应答会给错。应答里带 OPT 的也不存
 *   （OPT 的「TTL」字段根本不是 TTL，递减会改坏它）。
 * - 键带上游地址和 RD/AD，切网时整体更换缓存和在途表。
 * - 拦截和用户规则在缓存之前判（LocalVpnService 的顺序），
 *   改了规则立刻生效，不会被缓存里的旧答案绕过去。
 *
 * 有界 LRU：条数和总字节双封顶，抓包式的域名洪水挤不爆内存。
 * 纯逻辑无安卓依赖，时钟由调用方传入，可单测。
 */
class DnsCache(
    private val maxEntries: Int = 512,
    private val maxBytes: Int = 2 * 1024 * 1024
) {
    private data class Key(val upstream: String, val host: String, val qtype: Int, val flags: Int)

    private class Entry(
        val response: ByteArray,
        val questionEnd: Int,
        /** 各记录 TTL 字段在应答里的偏移，命中时逐个递减。 */
        val ttlOffsets: List<Int>,
        val storedAtMs: Long,
        val expiresAtMs: Long
    )

    // accessOrder=true：get 也算用过，淘汰先淘汰最久没用的
    private val entries = LinkedHashMap<Key, Entry>(64, 0.75f, true)
    private var totalBytes = 0

    /**
     * 命中返回可直接回给系统的应答（事务 ID 和问题段换成这次查询的，
     * 域名大小写原样回——解析器可能按大小写校验），未命中/过期返回 null。
     */
    @Synchronized
    fun get(
        queryDns: ByteArray,
        host: String,
        qtype: Int,
        upstream: String,
        nowMs: Long
    ): ByteArray? {
        val flags = queryFlags(queryDns) ?: return null
        val key = Key(upstream, normalize(host), qtype, flags)
        val entry = entries[key] ?: return null
        if (nowMs >= entry.expiresAtMs) {
            remove(key, entry)
            return null
        }
        val queryQuestionEnd = queryDns.size
        val cached = entry.response
        val out = ByteArray(queryQuestionEnd + (cached.size - entry.questionEnd))
        // 头用缓存的（标志位、计数），事务 ID 换这次的；问题段用这次的
        System.arraycopy(cached, 0, out, 0, 12)
        out[0] = queryDns[0]
        out[1] = queryDns[1]
        System.arraycopy(queryDns, 12, out, 12, queryQuestionEnd - 12)
        System.arraycopy(
            cached, entry.questionEnd, out, queryQuestionEnd,
            cached.size - entry.questionEnd
        )
        val elapsedSeconds = ((nowMs - entry.storedAtMs) / 1000).toInt()
        if (elapsedSeconds > 0) {
            val shift = queryQuestionEnd - entry.questionEnd
            for (offset in entry.ttlOffsets) {
                val at = offset + shift
                val remaining = (u32(out, at) - elapsedSeconds).coerceAtLeast(0)
                out[at] = (remaining shr 24).toByte()
                out[at + 1] = (remaining shr 16).toByte()
                out[at + 2] = (remaining shr 8).toByte()
                out[at + 3] = remaining.toByte()
            }
        }
        return out
    }

    /** 存一条上游应答。不合规矩的（见类注释）静默不存，转发照常。 */
    @Synchronized
    fun put(
        queryDns: ByteArray,
        host: String,
        qtype: Int,
        upstream: String,
        response: ByteArray,
        nowMs: Long
    ) {
        val flags = queryFlags(queryDns) ?: return
        if (response.size < 12 || response.size > MAX_ENTRY_BYTES) return
        if (response[2].toInt() and 0x80 == 0) return // 不是应答
        if (DnsPacket.isTruncated(response)) return
        if (u16(response, 4) != 1) return
        // 应答的问题段必须和这次查询对上，别把串话的包存下来
        val question = DnsPacket.parseQuestion(response) ?: return
        if (!question.first.equals(host.trimEnd('.'), ignoreCase = true)) return
        if (question.second != qtype) return
        val questionEnd = dnsQuestionEnd(response) ?: return

        val anCount = u16(response, 6)
        val nsCount = u16(response, 8)
        val arCount = u16(response, 10)
        val ttlOffsets = mutableListOf<Int>()
        var minAnswerTtl = Long.MAX_VALUE
        var negativeTtl: Long? = null
        var pos = questionEnd
        for (section in 0..2) {
            val count = when (section) {
                0 -> anCount
                1 -> nsCount
                else -> arCount
            }
            repeat(count) {
                pos = skipName(response, pos) ?: return
                if (pos + 10 > response.size) return
                val type = u16(response, pos)
                if (type == 41) return // OPT：TTL 字段是扩展标志，不能动
                val ttl = u32(response, pos + 4)
                val rdLength = u16(response, pos + 8)
                val rdata = pos + 10
                if (rdata + rdLength > response.size) return
                ttlOffsets += pos + 4
                if (section == 0 && ttl < minAnswerTtl) minAnswerTtl = ttl
                if (section == 1 && type == 6) {
                    // SOA：mname、rname 之后 5 个 u32，最后一个是 minimum
                    var p = skipName(response, rdata) ?: return
                    p = skipName(response, p) ?: return
                    if (p + 20 <= rdata + rdLength) {
                        negativeTtl = minOf(ttl, u32(response, p + 16))
                    }
                }
                pos = rdata + rdLength
            }
        }

        val rcode = response[3].toInt() and 0x0F
        val lifetimeSeconds = when {
            rcode == 0 && anCount > 0 -> minAnswerTtl
            (rcode == 3 || (rcode == 0 && anCount == 0)) && negativeTtl != null ->
                negativeTtl!!
            else -> return
        }.coerceAtMost(MAX_LIFETIME_SECONDS.toLong())
        if (lifetimeSeconds <= 0) return

        val key = Key(upstream, normalize(host), qtype, flags)
        entries.remove(key)?.let { totalBytes -= it.response.size }
        val entry = Entry(
            response.copyOf(), questionEnd, ttlOffsets,
            nowMs, nowMs + lifetimeSeconds * 1000L
        )
        entries[key] = entry
        totalBytes += entry.response.size
        // 双封顶淘汰最久没用的；刚存的这条在队尾，不会先被挤掉
        val iterator = entries.entries.iterator()
        while ((entries.size > maxEntries || totalBytes > maxBytes) && iterator.hasNext()) {
            val eldest = iterator.next()
            totalBytes -= eldest.value.response.size
            iterator.remove()
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        totalBytes = 0
    }

    private fun remove(key: Key, entry: Entry) {
        if (entries.remove(key) === entry) totalBytes -= entry.response.size
    }

    private fun normalize(host: String): String = normalizeHostName(host)

    /** 跳过记录里的域名（标签或压缩指针），越界返回 null。 */
    private fun skipName(dns: ByteArray, start: Int): Int? {
        var pos = start
        while (pos < dns.size) {
            val len = dns[pos].toInt() and 0xFF
            when {
                len == 0 -> return pos + 1
                len and 0xC0 == 0xC0 -> return if (pos + 2 <= dns.size) pos + 2 else null
                len and 0xC0 != 0 -> return null
                else -> pos += 1 + len
            }
        }
        return null
    }

    /** TTL 是无符号 32 位，用 Long 读，免得大 TTL 变负数。 */
    private fun u32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    companion object {
        internal fun queryFlags(queryDns: ByteArray): Int? {
            if (queryDns.size < 12 || queryDns[2].toInt() and 0xF8 != 0 || queryDns[3].toInt() and 0x10 != 0) return null
            if (u16(queryDns, 4) != 1 || u16(queryDns, 6) != 0 || u16(queryDns, 8) != 0 || u16(queryDns, 10) != 0) return null
            if (dnsQuestionEnd(queryDns) != queryDns.size || u16(queryDns, queryDns.size - 2) != 1) return null
            return (queryDns[2].toInt() and 0x01) or ((queryDns[3].toInt() and 0x20) shl 1)
        }

        private fun u16(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

        private const val MAX_LIFETIME_SECONDS = 600
        private const val MAX_ENTRY_BYTES = 4096
    }
}
