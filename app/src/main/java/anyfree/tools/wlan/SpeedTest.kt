package anyfree.tools.wlan

import java.util.Locale

/**
 * 真下载测速：拉一段真实数据算吞吐，回答“4K 为什么加载不出来”。
 * 协商速率只是 WiFi 链路的理论上限，不能拿它冒充下载速度。
 *
 * 测法：连上后丢掉头 1 秒（TCP 慢启动，算进去会低估），
 * 之后最多测 8 秒或下满 100MB 就停，免得在流量下把套餐吃掉。
 * 几个公开测速源轮着试，哪个通了用哪个；全不通就如实失败，不编数字。
 */
object SpeedTest {

    data class Sample(val timeMs: Long, val totalBytes: Long)

    data class Result(
        val mbps: Double,
        val bytes: Long,
        val source: String
    )

    const val WARMUP_MS = 1000L
    const val MEASURE_MS = 8000L
    const val MAX_BYTES = 100L * 1024 * 1024
    /** 上传封顶小一点，户外流量下不把套餐吃掉。 */
    const val UPLOAD_MAX_BYTES = 50L * 1024 * 1024
    const val LIGHT_DOWNLOAD_BYTES = 12L * 1024 * 1024
    const val LIGHT_UPLOAD_BYTES = 8L * 1024 * 1024
    /** 低于这个量说明源根本没真下起来，换下一个源。 */
    const val MIN_BYTES = 256L * 1024

    /** 纯函数：字节数和耗时换算 Mbps。 */
    fun mbps(bytes: Long, elapsedMs: Long): Double =
        if (bytes <= 0 || elapsedMs <= 0) 0.0
        else bytes * 8.0 / (elapsedMs / 1000.0) / 1_000_000.0

    /**
     * 纯函数：用采样点算稳态速度。丢掉头 [WARMUP_MS] 的慢启动段，
     * 只拿预热之后首尾两点算；预热后采样不足就退回全程平均。
     */
    fun steadyMbps(samples: List<Sample>): Double {
        if (samples.size < 2) return 0.0
        val start = samples.first()
        val afterWarmup = samples.firstOrNull { it.timeMs - start.timeMs >= WARMUP_MS }
        val last = samples.last()
        val from = if (afterWarmup != null && last.timeMs - afterWarmup.timeMs >= 250 &&
            last.totalBytes > afterWarmup.totalBytes) {
            afterWarmup
        } else {
            start
        }
        return mbps(last.totalBytes - from.totalBytes, last.timeMs - from.timeMs)
    }

    /** 纯函数：一句话结论，对着看视频的实际门槛说。 */
    fun verdict(mbps: Double): String = when {
        mbps >= 50 -> "4K 余量充足"
        mbps >= 25 -> "可试 4K"
        mbps >= 10 -> "适合 1080p"
        mbps >= 5 -> "适合 720p"
        mbps >= 2 -> "适合看网页"
        mbps > 0 -> "带宽较低"
        else -> "没测出来"
    }

    /** 纯函数：上传一句话结论，对着直播和视频通话的实际门槛说。 */
    fun uploadVerdict(mbps: Double): String = when {
        mbps >= 50 -> "发大文件很快"
        mbps >= 20 -> "直播带宽足"
        mbps >= 10 -> "适合视频通话"
        mbps >= 5 -> "适合语音"
        mbps > 0 -> "上传很慢"
        else -> "没测出来"
    }

    /** 纯函数：速度显示，百兆以上取整，低速留一位小数看得出差别。 */
    fun formatMbps(mbps: Double): String = when {
        mbps <= 0 -> "—"
        mbps >= 100 -> String.format(Locale.CHINA, "%.0f", mbps)
        else -> String.format(Locale.CHINA, "%.1f", mbps)
    }

    /**
     * 停下/超时看门狗：另起守护线程盯 [shouldContinue] 和总时限，
     * 一触发就调 [onStop]（断连接）。原先只在每轮 read/write 之间查
     * 停下：下载 read 最多堵 5 秒读超时，上传 write 堵在发送缓冲上
     * 没有写超时，服务端不收时点「停下」能挂几分钟、线程和连接都
     * 收不回来。断连接是唯一能把堵住的 read/write 顶出来的办法。
     * 返回取消函数，测速正常结束时调，别误断下一轮的连接。
     */
    internal fun startStopWatchdog(
        shouldContinue: () -> Boolean,
        timeoutMs: Long,
        onStop: () -> Unit
    ): () -> Unit {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        val thread = Thread({
            while (!cancelled.get()) {
                if (!shouldContinue() || System.nanoTime() >= deadlineNanos) {
                    if (!cancelled.get()) runCatching { onStop() }
                    break
                }
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "speedtest-watchdog").apply { isDaemon = true; start() }
        return {
            cancelled.set(true)
            thread.interrupt()
        }
    }

}
