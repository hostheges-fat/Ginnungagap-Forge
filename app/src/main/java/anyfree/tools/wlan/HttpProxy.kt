package anyfree.tools.wlan

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * HTTP 代理报文处理（纯 JVM，无安卓依赖，可单测）。
 * 关键点：请求头用原始字节流逐段读，绝不用 BufferedReader——
 * 它会把头后面的请求体一起预读进缓冲区，转发时就丢了。
 * 一条连接只处理一个请求并声明 Connection: close，换取分帧简单可靠；
 * 请求体/响应体按 Content-Length、chunked（含 trailer）、无长度读到 EOF 三种分帧原样搬运。
 */
/**
 * 正文进展下限：单次读超时（30 秒）挡不住滴水慢发——每 29 秒给
 * 一字节，读超时永不触发，一条连接槽（共 64 条）能被占到天荒
 * 地老，报文头和 trailer 早已分别封了整段时限和总量，正文是
 * 漏网。正文不能套整段时限（大文件/流式响应合法地慢），改认
 * 进展：一个窗口内搬够 [minBytes] 就重新起窗，窗口到期还没
 * 搬够判死。默认 3 分钟 4KB≈23B/s：滴水（约 0.03B/s）差三个
 * 量级，慢到 1KB/s 的上传/下载、逐字流式响应都远在下限之上；
 * 真正无数据的长停顿本来就被 30 秒读超时断了，不靠这里。
 * 时间由调用方注入（单调时钟毫秒），可单测。
 */
class BodyProgressGuard(
    private val windowMs: Long = 180_000,
    private val minBytes: Long = 4_096,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private var windowStartMs = nowMs()
    private var windowBytes = 0L

    /** 记一笔已搬字节；返回 false 表示窗口到期进展不足、该断。 */
    fun onProgress(bytes: Int): Boolean {
        if (bytes <= 0) return true
        windowBytes += bytes
        val now = nowMs()
        if (windowBytes >= minBytes) {
            windowBytes = 0
            windowStartMs = now
            return true
        }
        return now - windowStartMs < windowMs
    }
}

object HttpProxy {

    private const val MAX_HEAD_BYTES = 64 * 1024
    private const val MAX_LINE_BYTES = 8 * 1024

    data class Head(val startLine: String, val headers: List<Pair<String, String>>) {
        fun header(name: String): String? =
            headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

        val method: String get() = startLine.substringBefore(' ')
        val target: String get() = startLine.split(' ').getOrNull(1) ?: ""
        val statusCode: Int get() = startLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
    }

    data class Target(val host: String, val port: Int, val pathQuery: String)

    /** 读到空行为止的报文头；EOF/超限/格式坏返回 null。流里头之后的字节原样保留。 */
    fun readHead(input: InputStream): Head? {
        val lines = mutableListOf<String>()
        var total = 0
        while (true) {
            val line = readLine(input) ?: return null
            total += line.length + 2
            if (total > MAX_HEAD_BYTES) return null
            if (line.isEmpty()) break
            lines += line
        }
        if (lines.isEmpty() || lines[0].split(' ').size < 2) return null
        val headers = mutableListOf<Pair<String, String>>()
        for (raw in lines.drop(1)) {
            // 折行（以空白开头）按 RFC 并入上一条
            if ((raw.startsWith(' ') || raw.startsWith('\t')) && headers.isNotEmpty()) {
                val last = headers.removeAt(headers.lastIndex)
                headers += last.first to (last.second + " " + raw.trim())
                continue
            }
            val colon = raw.indexOf(':')
            if (colon <= 0) return null
            headers += raw.substring(0, colon).trim() to raw.substring(colon + 1).trim()
        }
        return Head(lines[0], headers)
    }

    /**
     * 读一行（CRLF 或 LF 结尾），不含结尾；EOF 且无数据返回 null。
     * [guard] 只给 chunked 的块长行/trailer 用（正文的一部分，
     * 逐字节滴同样占槽）；报文头不传，头有整段时限管。
     */
    fun readLine(input: InputStream, guard: BodyProgressGuard? = null): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b >= 0 && guard != null && !guard.onProgress(1)) {
                throw IOException("body too slow")
            }
            if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1)
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.ISO_8859_1)
            }
            buf.write(b)
            if (buf.size() > MAX_LINE_BYTES) return null
        }
    }

    /**
     * 解析明文代理请求目标：绝对 URI（http://host:port/path?q）优先，
     * 其次 origin-form（/path）+ Host 头。解析不了返回 null。
     */
    fun parseTarget(head: Head): Target? {
        val target = head.target
        if (target.startsWith("http://", ignoreCase = true) ||
            target.startsWith("https://", ignoreCase = true)
        ) {
            val uri = runCatching { java.net.URI(target) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            val defaultPort = if (target.startsWith("https://", ignoreCase = true)) 443 else 80
            val path = uri.rawPath?.ifEmpty { "/" } ?: "/"
            val pathQuery = if (uri.rawQuery != null) "$path?${uri.rawQuery}" else path
            return Target(host, if (uri.port > 0) uri.port else defaultPort, pathQuery)
        }
        val hostHeader = head.header("Host") ?: return null
        val (host, port) = parseHostPort(hostHeader, 80) ?: return null
        return Target(host, port, target.ifEmpty { "/" })
    }

    /** CONNECT 的 authority-form：host:port 或 [IPv6]:port。 */
    fun parseAuthority(authority: String, defaultPort: Int): Pair<String, Int>? =
        parseHostPort(authority, defaultPort)

    private fun parseHostPort(value: String, defaultPort: Int): Pair<String, Int>? {
        val v = value.trim()
        if (v.isEmpty()) return null
        if (v.startsWith('[')) {
            val close = v.indexOf(']')
            if (close < 0) return null
            val host = v.substring(1, close)
            val rest = v.substring(close + 1)
            val port = when {
                rest.isEmpty() -> defaultPort
                rest.startsWith(':') -> rest.substring(1).toIntOrNull() ?: return null
                else -> return null
            }
            return if (host.isEmpty() || port !in 1..65535) null else host to port
        }
        val colon = v.lastIndexOf(':')
        if (colon < 0) return v to defaultPort
        val host = v.substring(0, colon)
        val port = v.substring(colon + 1).toIntOrNull() ?: return null
        return if (host.isEmpty() || port !in 1..65535) null else host to port
    }

    private val hopByHop = setOf(
        "connection", "proxy-connection", "keep-alive", "te", "trailer",
        "proxy-authorization", "proxy-authenticate", "upgrade"
    )

    /**
     * 组装转发给源站的请求头：目标改 origin-form，剥逐跳头和
     * Connection 里点名的头（Proxy-Authorization 绝不外传），
     * 缺 Host 时补上，声明 Connection: close。Transfer-Encoding 保留（体原样搬）。
     */
    fun forwardRequestHead(head: Head, target: Target): ByteArray {
        val named = connectionTokens(head)
        val sb = StringBuilder()
        sb.append(head.method).append(' ').append(target.pathQuery).append(" HTTP/1.1\r\n")
        var hasHost = false
        for ((name, value) in head.headers) {
            val lower = name.lowercase()
            if (lower in hopByHop || lower in named) continue
            if (lower == "host") hasHost = true
            sb.append(name).append(": ").append(value).append("\r\n")
        }
        if (!hasHost) {
            val hostValue = if (':' in target.host) "[${target.host}]" else target.host
            sb.append("Host: ").append(hostValue)
            if (target.port != 80 && target.port != 443) sb.append(':').append(target.port)
            sb.append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    /** 组装回给客户端的响应头：剥逐跳头，声明 Connection: close，其余原样。 */
    fun forwardResponseHead(head: Head): ByteArray {
        val named = connectionTokens(head)
        val sb = StringBuilder()
        sb.append(head.startLine).append("\r\n")
        for ((name, value) in head.headers) {
            val lower = name.lowercase()
            if (lower in hopByHop || lower in named) continue
            sb.append(name).append(": ").append(value).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun connectionTokens(head: Head): Set<String> =
        head.headers
            .filter { it.first.equals("Connection", ignoreCase = true) }
            .flatMap { it.second.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    /**
     * 按分帧把报文体从 input 原样搬到 output，返回搬运字节数。
     * [noBody] 为真（HEAD 响应、1xx、204、304）直接返回 0。
     * 请求无长度视为无体；响应无长度读到 EOF（已声明 Connection: close）。
     * 分帧损坏抛 IOException，调用方断开连接即可。
     */
    fun copyBody(
        input: InputStream, output: OutputStream, head: Head,
        isResponse: Boolean, noBody: Boolean = false,
        guard: BodyProgressGuard? = null
    ): Long {
        if (noBody) return 0
        val encoding = head.header("Transfer-Encoding")?.lowercase()
        if (encoding != null && encoding.contains("chunked")) return copyChunked(input, output, guard)
        val length = head.header("Content-Length")?.toLongOrNull()
        if (length != null) {
            if (length < 0) throw IOException("bad content-length")
            return copyExactly(input, output, length, guard)
        }
        if (head.header("Content-Length") != null) throw IOException("bad content-length")
        return if (isResponse) copyToEof(input, output, guard) else 0
    }

    /** 响应是否有体：HEAD 请求的响应、1xx、204、304 无体。 */
    fun responseHasNoBody(requestMethod: String, statusCode: Int): Boolean =
        requestMethod.equals("HEAD", ignoreCase = true) ||
            statusCode in 100..199 || statusCode == 204 || statusCode == 304

    private fun copyChunked(input: InputStream, output: OutputStream, guard: BodyProgressGuard?): Long {
        var total = 0L
        while (true) {
            val sizeLine = readLine(input, guard) ?: throw IOException("chunked eof")
            val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                ?: throw IOException("bad chunk size")
            if (size < 0) throw IOException("bad chunk size")
            output.write((sizeLine + "\r\n").toByteArray(Charsets.ISO_8859_1))
            total += sizeLine.length + 2
            if (size == 0L) {
                // trailer 行原样转发到空行。trailer 是头不是正文：
                // 原先只封单行 8KB、行数不限，对端每隔几秒滴一行
                // 就能永久占住代理连接槽（单次读超时永不触发），
                // 还把无限 trailer 转发给客户端。总量按报文头
                // 同口径封顶，超了断连接（与 RouterHttp 一致）。
                var trailerBytes = 0
                while (true) {
                    val trailer = readLine(input, guard) ?: throw IOException("chunked trailer eof")
                    trailerBytes += trailer.length + 2
                    if (trailerBytes > MAX_HEAD_BYTES) {
                        throw IOException("chunked trailer too large")
                    }
                    output.write((trailer + "\r\n").toByteArray(Charsets.ISO_8859_1))
                    total += trailer.length + 2
                    if (trailer.isEmpty()) break
                }
                output.flush()
                return total
            }
            total += copyExactly(input, output, size, guard)
            // 块数据后的 CRLF
            val cr = input.read(); val lf = input.read()
            if (cr != '\r'.code || lf != '\n'.code) throw IOException("bad chunk ending")
            if (guard != null && !guard.onProgress(2)) throw IOException("body too slow")
            output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
            total += 2
        }
    }

    private fun copyExactly(
        input: InputStream, output: OutputStream, length: Long, guard: BodyProgressGuard?
    ): Long {
        var remaining = length
        val buf = ByteArray(16384)
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) throw IOException("body eof, $remaining bytes missing")
            output.write(buf, 0, n)
            remaining -= n
            // 字节先记账（chunked 下后续块长行还要靠它判进展），
            // 但正好搬完就不判死：小正文慢吞吞到齐了不该在
            // 最后一字节上被断成截断
            val alive = guard?.onProgress(n) ?: true
            if (!alive && remaining > 0) throw IOException("body too slow")
        }
        output.flush()
        return length
    }

    private fun copyToEof(
        input: InputStream, output: OutputStream, guard: BodyProgressGuard?
    ): Long {
        var total = 0L
        val buf = ByteArray(16384)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            total += n
            if (guard != null && !guard.onProgress(n)) throw IOException("body too slow")
        }
        output.flush()
        return total
    }
}
