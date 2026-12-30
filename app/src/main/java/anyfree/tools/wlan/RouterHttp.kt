package anyfree.tools.wlan

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.Charset

/**
 * 路由器明文 HTTP 的裸 socket 传输，只给 ZteRouter 用。
 *
 * 为什么不用 HttpURLConnection：它受 network_security_config 的
 * 明文放行表管辖，表里只能逐个列 IP。网关是系统给的任意地址
 * （用户改过网段就是 192.168.7.1、10.10.10.1 这类表外地址），
 * 表外网关的探查/切信道/重启会被系统直接拦成「连不上」，
 * 明明路由器就在眼前。放宽成全局明文又太松。
 *
 * 裸 socket 不受明文表管辖，所以安全边界全靠调用方：
 * ZteRouter 只连已确认的当前网关 IP、每个请求/跳转/表单
 * action 都过同主机同端口校验、含密码只许 POST。这里再兜
 * 一层：只连调用方给的 IP 字面量（不解析主机名）、请求行
 * 和头值拒绝控制字符（防请求走私）、响应头/正文封顶、
 * 整段共用调用方的截止时刻（滴水慢发也拖不久）。
 */
internal data class RouterHttpResult(
    val code: Int,
    val body: String,
    val location: String,
    val setCookies: List<String>
)

internal object RouterHttp {

    /** 正文最多留这么多字符，与原先 readCappedText 的口径一致。 */
    private const val MAX_BODY_CHARS = 256 * 1024

    /** 解码前字节封顶：UTF-8 每字最多 3 字节，够装满上面的字符数。 */
    private const val MAX_BODY_BYTES = MAX_BODY_CHARS * 3

    /** 状态行+全部响应头封顶，超了整份放弃。 */
    private const val MAX_HEAD_BYTES = 64 * 1024

    /**
     * URL 的请求目标（路径+查询串）。空路径归一成 /，片段不发送。
     * 路径/查询里带空格或控制字符直接拒绝：拼进请求行就是走私，
     * 正经路由器页面地址不会有这种字符。纯函数。
     */
    internal fun requestTarget(url: String): String? {
        val parsed = runCatching { URL(url) }.getOrNull() ?: return null
        if (parsed.userInfo != null) return null
        val path = parsed.path.ifEmpty { "/" }
        val target = if (parsed.query.isNullOrEmpty()) path
        else "$path?${parsed.query}"
        if (target.any { it <= ' ' || it == '\u007F' }) return null
        return target
    }

    /** 头值能不能原样写出去：带 CR/LF 的一律不写，防头注入。纯函数。 */
    internal fun isSafeHeaderValue(value: String): Boolean =
        value.none { it == '\r' || it == '\n' || it == '\u0000' }

    /**
     * 发一个请求到 [host]:[port] 并读完响应。host 必须是 IP
     * 字面量（调用方已确认的网关），这里不做 DNS 解析。
     * 连不上/写不出/响应头不完整返回 null；正文读到一半断了
     * 或预算耗光，保留已读部分照常返回（表单可能就在里面）。
     * 阻塞调用，放 IO 线程。
     */
    fun execute(
        host: String,
        port: Int,
        method: String,
        target: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
        deadlineNanos: Long
    ): RouterHttpResult? {
        if (!isIpLiteral(host)) return null
        val budgetMs = RuleSetUpdate.stepTimeoutMs(
            deadlineNanos, System.nanoTime(), 60_000
        )
        if (budgetMs <= 0) return null
        val socket = Socket()
        // 单次读超时挡不住滴水慢发（响应头阶段同理，写请求体
        // 堵住也没有写超时）：到整次操作截止时刻关 socket
        // 把堵住的读写顶出来。看门狗按剩余预算走。
        val cancelWatchdog = SpeedTest.startStopWatchdog(
            { true }, budgetMs.toLong()
        ) { runCatching { socket.close() } }
        try {
            val connectMs = RuleSetUpdate.stepTimeoutMs(
                deadlineNanos, System.nanoTime(), 4000
            ).coerceAtLeast(1)
            socket.connect(
                InetSocketAddress(InetAddress.getByName(host), port),
                connectMs
            )
            socket.soTimeout = RuleSetUpdate.stepTimeoutMs(
                deadlineNanos, System.nanoTime(), 6000
            ).coerceAtLeast(1)
            val request = buildRequest(host, port, method, target, headers, body)
                ?: return null
            val out = socket.getOutputStream()
            out.write(request)
            if (body != null) out.write(body)
            out.flush()
            val input = BufferedInputStream(socket.getInputStream())
            // 100 Continue 这类 1xx 只是中间响应，跳过它的头继续读正式响应
            repeat(4) {
                val head = readHead(input, deadlineNanos) ?: return null
                if (head.code in 100..199 && head.code != 101) {
                    return@repeat
                }
                val bytes = readBody(input, head, deadlineNanos)
                return RouterHttpResult(
                    code = head.code,
                    body = decodeBody(bytes, head.contentType),
                    location = head.location,
                    setCookies = head.setCookies
                )
            }
            return null
        } catch (_: Exception) {
            return null
        } finally {
            cancelWatchdog()
            runCatching { socket.close() }
        }
    }

    private fun buildRequest(
        host: String,
        port: Int,
        method: String,
        target: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?
    ): ByteArray? {
        if (method.any { it <= ' ' }) return null
        if (target.any { it <= ' ' || it == '\u007F' }) return null
        val text = StringBuilder()
        text.append(method).append(' ').append(target).append(" HTTP/1.1\r\n")
        text.append("Host: ").append(host)
        if (port != 80) text.append(':').append(port)
        text.append("\r\n")
        for ((name, value) in headers) {
            if (name.any { it <= ' ' || it == ':' }) continue
            if (!isSafeHeaderValue(value)) continue
            text.append(name).append(": ").append(value).append("\r\n")
        }
        // 不广告 gzip：裸 socket 没法像 HttpURLConnection 那样透明解压，
        // 让路由器直接发明文，页面大小封顶也按明文算得准
        text.append("Accept-Encoding: identity\r\n")
        if (body != null) {
            text.append("Content-Length: ").append(body.size).append("\r\n")
        }
        text.append("Connection: close\r\n\r\n")
        return text.toString().toByteArray(Charsets.UTF_8)
    }

    private class Head(
        val code: Int,
        val location: String,
        val setCookies: List<String>,
        val contentType: String,
        val contentLength: Long?,
        val chunked: Boolean
    )

    /** 读状态行+响应头。格式不对/超封顶/预算耗光返回 null。 */
    private fun readHead(input: InputStream, deadlineNanos: Long): Head? {
        var budget = MAX_HEAD_BYTES
        fun line(): String? {
            val (text, used) = readLine(input, budget, deadlineNanos)
                ?: return null
            budget -= used
            return text
        }
        val status = line() ?: return null
        val code = parseStatusCode(status) ?: return null
        var location = ""
        var contentType = ""
        var contentLength: Long? = null
        var chunked = false
        val setCookies = mutableListOf<String>()
        while (true) {
            val header = line() ?: return null
            if (header.isEmpty()) break
            val colon = header.indexOf(':')
            if (colon <= 0) continue
            val name = header.substring(0, colon).trim().lowercase()
            val value = header.substring(colon + 1).trim()
            when (name) {
                "location" -> location = value
                "set-cookie" -> if (setCookies.size < 32) setCookies += value
                "content-type" -> contentType = value
                "content-length" ->
                    contentLength = value.toLongOrNull()?.takeIf { it >= 0 }
                "transfer-encoding" ->
                    if (value.contains("chunked", ignoreCase = true)) {
                        chunked = true
                    }
            }
        }
        return Head(code, location, setCookies, contentType, contentLength, chunked)
    }

    /** 状态行认 HTTP/1.x 三位码，其余不认。纯函数。 */
    internal fun parseStatusCode(statusLine: String): Int? {
        val parts = statusLine.split(' ', limit = 3)
        if (parts.size < 2) return null
        if (!parts[0].startsWith("HTTP/", ignoreCase = true)) return null
        return parts[1].toIntOrNull()?.takeIf { it in 100..599 }
    }

    /**
     * 读一行（CRLF 或 LF 结尾），返回文本与消耗的字节数。
     * 超过 [maxBytes]、预算耗光、流先断都返回 null。
     */
    private fun readLine(
        input: InputStream,
        maxBytes: Int,
        deadlineNanos: Long
    ): Pair<String, Int>? {
        val out = ByteArrayOutputStream()
        var used = 0
        while (true) {
            if (System.nanoTime() >= deadlineNanos) return null
            val b = try {
                input.read()
            } catch (_: Exception) {
                return null
            }
            if (b < 0) return null
            used++
            if (used > maxBytes) return null
            if (b == '\n'.code) break
            out.write(b)
        }
        val bytes = out.toByteArray()
        val end = if (bytes.isNotEmpty() &&
            bytes[bytes.size - 1] == '\r'.code.toByte()
        ) bytes.size - 1 else bytes.size
        return String(bytes, 0, end, Charsets.UTF_8) to used
    }

    /**
     * 按分帧读正文：chunked / Content-Length / 关连接定界。
     * 204/304 无正文。封顶 [MAX_BODY_BYTES]，读到一半断了
     * 或预算耗光就交已读部分，不整份丢弃。
     */
    private fun readBody(
        input: InputStream,
        head: Head,
        deadlineNanos: Long
    ): ByteArray {
        if (head.code == 204 || head.code == 304) return ByteArray(0)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        fun expired() = System.nanoTime() >= deadlineNanos
        fun pump(limit: Long): Boolean {
            var remaining = limit
            while (remaining > 0 && out.size() < MAX_BODY_BYTES) {
                if (expired()) return false
                val want = minOf(
                    buffer.size.toLong(), remaining,
                    (MAX_BODY_BYTES - out.size()).toLong()
                ).toInt()
                val n = try {
                    input.read(buffer, 0, want)
                } catch (_: Exception) {
                    return false
                }
                if (n < 0) return false
                out.write(buffer, 0, n)
                remaining -= n
            }
            return true
        }
        when {
            head.chunked -> {
                while (out.size() < MAX_BODY_BYTES && !expired()) {
                    val (sizeLine, _) = readLine(input, 1024, deadlineNanos)
                        ?: break
                    val size = sizeLine.substringBefore(';').trim()
                        .toLongOrNull(16)?.takeIf { it >= 0 } ?: break
                    if (size == 0L) {
                        // 尾部头读到空行为止，封顶防拖
                        var trailerBudget = 8192
                        while (trailerBudget > 0) {
                            val (trailer, used) = readLine(
                                input, trailerBudget, deadlineNanos
                            ) ?: break
                            trailerBudget -= used
                            if (trailer.isEmpty()) break
                        }
                        break
                    }
                    if (!pump(size)) break
                    // 每块后面跟一个 CRLF
                    val (crlf, _) = readLine(input, 1024, deadlineNanos)
                        ?: break
                    if (crlf.isNotEmpty()) break
                }
            }
            head.contentLength != null -> pump(head.contentLength)
            else -> pump(Long.MAX_VALUE)
        }
        return out.toByteArray()
    }

    /**
     * 正文解码：认 Content-Type 里声明的 charset（老路由器
     * 页面有 GBK 的），没声明或认不出按 UTF-8。字符数封顶。
     */
    internal fun decodeBody(bytes: ByteArray, contentType: String): String {
        val charsetName = Regex(
            "charset\\s*=\\s*\"?([A-Za-z0-9._-]+)", RegexOption.IGNORE_CASE
        ).find(contentType)?.groupValues?.get(1)
        val charset = charsetName?.let {
            runCatching { Charset.forName(it) }.getOrNull()
        } ?: Charsets.UTF_8
        val text = String(bytes, charset)
        return if (text.length > MAX_BODY_CHARS) {
            text.substring(0, MAX_BODY_CHARS)
        } else {
            text
        }
    }
}
