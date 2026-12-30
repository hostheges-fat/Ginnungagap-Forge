package anyfree.tools.wlan

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

internal class SpeedTransfer(
    private val route: SpeedRoute,
    val keepGoing: () -> Boolean,
    val progress: (Double?) -> Unit,
    private val loading: (Boolean) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    var transferred = 0L
        private set

    fun download(): SpeedTest.Result? {
        val limit = if (route.metered) SpeedTest.LIGHT_DOWNLOAD_BYTES else SpeedTest.MAX_BYTES
        val sources = listOf(
            "Cloudflare" to "https://speed.cloudflare.com/__down?bytes=${minOf(limit, 100_000_000)}",
            "CacheFly" to "https://cachefly.cachefly.net/100mb.test",
            "OVH" to "https://proof.ovh.net/files/100Mb.dat"
        )
        for ((name, url) in sources) {
            if (!keepGoing() || limit - transferred < SpeedTest.MIN_BYTES) break
            progress(null)
            attempt(name, url, limit, upload = false)?.let { return it }
        }
        return null
    }

    fun upload(): SpeedTest.Result? {
        val limit = if (route.metered) SpeedTest.LIGHT_UPLOAD_BYTES else SpeedTest.UPLOAD_MAX_BYTES
        return attempt("Cloudflare", "https://speed.cloudflare.com/__up", limit, upload = true)
    }

    private fun attempt(name: String, url: String, limit: Long, upload: Boolean): SpeedTest.Result? {
        if (!keepGoing()) return null
        val connection = runCatching { route.open(URL(url)) }.getOrNull() ?: return null
        val expired = AtomicBoolean()
        val timeout = SpeedTest.WARMUP_MS + SpeedTest.MEASURE_MS + if (upload) 12_000 else 7_000
        val cancel = SpeedTest.startStopWatchdog(keepGoing, timeout) {
            expired.set(true)
            connection.disconnect()
        }
        val samples = mutableListOf<SpeedTest.Sample>()
        val before = transferred
        val buffer = ByteArray(64 * 1024)
        fun record(count: Int): Boolean {
            val now = nowMs()
            transferred += count
            if (samples.isEmpty()) {
                samples += SpeedTest.Sample(now, 0)
                loading(true)
            }
            if (now - samples.last().timeMs >= 250) {
                samples += SpeedTest.Sample(now, transferred - before)
                progress(SpeedTest.steadyMbps(samples))
            }
            return now - samples.first().timeMs < SpeedTest.WARMUP_MS + SpeedTest.MEASURE_MS
        }
        fun length() = minOf(buffer.size.toLong(), limit - transferred).toInt()
        fun active() = !expired.get() && keepGoing() && transferred < limit
        fun result(): SpeedTest.Result? {
            val bytes = transferred - before
            if (bytes < SpeedTest.MIN_BYTES || samples.isEmpty()) return null
            samples += SpeedTest.Sample(nowMs(), bytes)
            val speed = SpeedTest.steadyMbps(samples)
            return if (speed > 0) SpeedTest.Result(speed, bytes, name) else null
        }
        return try {
            configure(connection, upload, buffer.size)
            if (!active()) return null
            if (upload) {
                connection.outputStream.use { output ->
                    while (active()) {
                        val count = length()
                        output.write(buffer, 0, count)
                        if (!record(count)) break
                    }
                    loading(false)
                }
                if (keepGoing() && connection.responseCode !in 200..299) return null
            } else {
                if (connection.responseCode != 200) return null
                connection.inputStream.use { input ->
                    while (active()) {
                        val count = input.read(buffer, 0, length())
                        if (count <= 0 || !record(count)) break
                    }
                    loading(false)
                }
            }
            if (expired.get() && keepGoing()) null else result()
        } catch (_: Exception) {
            if (keepGoing()) null else result()
        } finally {
            loading(false)
            cancel()
            runCatching { connection.disconnect() }
        }
    }

    private fun configure(connection: HttpURLConnection, upload: Boolean, chunk: Int) = with(connection) {
        connectTimeout = 5000
        readTimeout = 5000
        useCaches = false
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", "AnyFREE-WLAN")
        setRequestProperty("Accept-Encoding", "identity")
        if (upload) {
            doOutput = true
            requestMethod = "POST"
            setChunkedStreamingMode(chunk)
            setRequestProperty("Content-Type", "application/octet-stream")
        }
    }
}
