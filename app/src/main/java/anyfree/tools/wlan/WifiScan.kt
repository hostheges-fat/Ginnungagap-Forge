package anyfree.tools.wlan

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.pow

data class ApInfo(
    val ssid: String,
    val rssi: Int,
    val frequencyMhz: Int,
    val channel: Int,
    val band: String,
    val bssid: String = "",
    /** 实际占用的中心频率（宽信道不在主信道上）；0 表示未知，用主信道频率。 */
    val centerFrequencyMhz: Int = 0,
    /** 实际占用带宽 MHz；未知按 20。 */
    val widthMhz: Int = 20,
    /** 系统记录的看到时刻（开机至今微秒）；0 表示未知。 */
    val timestampUs: Long = 0
) {
    val centerMhz: Int get() = if (centerFrequencyMhz > 0) centerFrequencyMhz else frequencyMhz
}

/** ScanResult.channelWidth 的取值映射；认不出的按 20，不编宽。 */
fun channelWidthMhz(code: Int): Int = when (code) {
    1 -> 40   // CHANNEL_WIDTH_40MHZ
    2 -> 80   // CHANNEL_WIDTH_80MHZ
    3 -> 160  // CHANNEL_WIDTH_160MHZ
    4 -> 80   // CHANNEL_WIDTH_80MHZ_PLUS_MHZ：两段各 80，只算第一段
    5 -> 320  // CHANNEL_WIDTH_320MHZ
    else -> 20
}

/** 信道号 -> 中心频率 MHz；认不出返回 0。 */
fun frequencyOfChannel(channel: Int, band: String): Int = when {
    band == "2.4GHz" && channel == 14 -> 2484
    band == "2.4GHz" && channel in 1..13 -> 2407 + 5 * channel
    band == "5GHz" && channel in 32..177 -> 5000 + 5 * channel
    band == "6GHz" && channel in 1..233 -> 5950 + 5 * channel
    else -> 0
}

/**
 * 邻居功率有多大比例落进目标频段：频谱重叠 MHz / 邻居带宽。
 * 邻居开 80MHz 时功率摊在 80MHz 上，落进一个 20MHz 信道的只有四分之一，
 * 但它同时压住四个 20MHz 信道——按主信道算会把另外三个说成空的。
 */
fun spectrumOverlap(
    targetCenterMhz: Int,
    targetWidthMhz: Int,
    neighborCenterMhz: Int,
    neighborWidthMhz: Int
): Double {
    if (targetCenterMhz <= 0 || neighborCenterMhz <= 0) return 0.0
    val targetWidth = targetWidthMhz.coerceIn(20, 320)
    val neighborWidth = neighborWidthMhz.coerceIn(20, 320)
    // 重叠不超过较窄一方的带宽：80MHz 邻居整个盖住 20MHz 信道也只重叠 20MHz
    val overlapMhz = minOf(
        minOf(targetWidth, neighborWidth).toDouble(),
        (targetWidth + neighborWidth) / 2.0 - abs(targetCenterMhz - neighborCenterMhz)
    )
    if (overlapMhz <= 0.0) return 0.0
    return (overlapMhz / neighborWidth).coerceAtMost(1.0)
}

fun channelOf(frequencyMhz: Int): Int = when {
    frequencyMhz == 2484 -> 14 // 14 信道和 13 差 12MHz，不套 5MHz 步进公式
    frequencyMhz in 2412..2472 -> (frequencyMhz - 2407) / 5
    frequencyMhz in 5000..5900 -> (frequencyMhz - 5000) / 5
    frequencyMhz >= 5955 -> (frequencyMhz - 5950) / 5
    else -> 0
}

fun bandOf(frequencyMhz: Int): String = when {
    frequencyMhz in 2400..2500 -> "2.4GHz"
    frequencyMhz in 5000..5900 -> "5GHz"
    frequencyMhz >= 5900 -> "6GHz"
    else -> ""
}

/** 一次扫描的结果：aps 是能用的，fromCache 表示没扫成新的、用的是系统缓存。 */
data class WifiScanOutcome(
    val aps: List<ApInfo>,
    val fromCache: Boolean,
    /** 缓存太旧被丢掉：界面该说稍后再试，而不是查定位。 */
    val cacheTooOld: Boolean
)

/**
 * 缓存扫描结果还能不能用。扫描被系统限流（前台 2 分钟 4 次）、
 * 失败或超时时，scanResults 给的是上次扫描的缓存——可能是在
 * 另一个地方、几小时前扫的。拿它算信道推荐，等于按旧环境
 * 劝用户切信道。只认 2 分钟内看到的（限流窗口内刚扫过，
 * 环境没变）；时刻未知或明显对不上的一律不用，不编新鲜。
 */
internal fun keepCachedScanResult(timestampUs: Long, nowUs: Long): Boolean {
    if (timestampUs <= 0) return false
    return nowUs - timestampUs in -5_000_000L..120_000_000L
}

/**
 * 按新鲜度挑能用的 AP：真扫到了全用；用缓存时只留够新的，
 * 并报有没有旧的被丢掉。纯函数，可单测。
 */
internal fun selectScanAps(
    aps: List<ApInfo>,
    fresh: Boolean,
    nowUs: Long
): Pair<List<ApInfo>, Boolean> {
    if (fresh) return aps to false
    val kept = aps.filter { keepCachedScanResult(it.timestampUs, nowUs) }
    return kept to (kept.size < aps.size)
}

/**
 * 触发一次扫描，等结果广播。广播带 EXTRA_RESULTS_UPDATED：
 * false 是这次扫描失败，缓存可能是旧的，按缓存口径过滤并
 * 如实报 fromCache；startScan 被限流返回 false、超时同理。
 * 没定位权限时系统会给空列表，调用方负责先要权限并说人话。
 */
@SuppressLint("MissingPermission")
suspend fun scanWifi(context: Context): WifiScanOutcome {
    val manager = context.applicationContext
        .getSystemService(Context.WIFI_SERVICE) as? WifiManager
        ?: return WifiScanOutcome(emptyList(), fromCache = false, cacheTooOld = false)

    val fresh = withTimeoutOrNull(12_000) {
        suspendCancellableCoroutine { cont ->
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    runCatching { context.unregisterReceiver(this) }
                    val updated = intent.getBooleanExtra(
                        WifiManager.EXTRA_RESULTS_UPDATED, false
                    )
                    if (cont.isActive) cont.resume(updated)
                }
            }
            // targetSdk 35：动态注册必须明说导出与否，系统广播也不
            // 靠豁免清单赌（各 ROM 豁免口径不一，缺标志在安卓 14+
            // 直接抛 SecurityException，调用方协程没兜底就是闪退）。
            // NOT_EXPORTED 不挡系统发来的扫描结果，只挡别的 app 伪造。
            // 注册真失败了当扫描失败走缓存口径，不把异常抛给界面。
            val registered = runCatching {
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            }.isSuccess
            if (!registered) {
                if (cont.isActive) cont.resume(false)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                runCatching { context.unregisterReceiver(receiver) }
            }
            // 缺 CHANGE_WIFI_STATE 等权限时 startScan 抛 SecurityException，
            // 当扫描失败处理（读缓存），不崩
            @Suppress("DEPRECATION")
            val started = try {
                manager.startScan()
            } catch (_: SecurityException) {
                false
            }
            if (!started) {
                runCatching { context.unregisterReceiver(receiver) }
                if (cont.isActive) cont.resume(false)
            }
        }
    }
    // fresh 为 null 表示超时，false 表示扫描失败/被限流：都读缓存，
    // 但只认够新的，不拿旧环境的结果冒充刚扫的
    @Suppress("DEPRECATION")
    val results = runCatching { manager.scanResults }.getOrNull().orEmpty()
    val aps = results
        .map {
            ApInfo(
                ssid = it.SSID.orEmpty(),
                rssi = it.level,
                frequencyMhz = it.frequency,
                channel = channelOf(it.frequency),
                band = bandOf(it.frequency),
                bssid = it.BSSID.orEmpty(),
                centerFrequencyMhz = it.centerFreq0,
                widthMhz = channelWidthMhz(it.channelWidth),
                timestampUs = it.timestamp
            )
        }
        .filter { it.channel > 0 }
        .sortedByDescending { it.rssi }
    val isFresh = fresh == true
    val (kept, droppedOld) = selectScanAps(
        aps, isFresh, SystemClock.elapsedRealtime() * 1000
    )
    return WifiScanOutcome(
        aps = kept,
        fromCache = !isFresh && kept.isNotEmpty(),
        cacheTooOld = droppedOld && kept.isEmpty()
    )
}

data class ChannelAdvice(
    val band: String,
    val bestChannel: Int,
    val reason: String,
    /** 信道 -> 干扰分，越低越空 */
    val scores: List<Pair<Int, Double>>
)

/**
 * 干扰分：信号越强的邻居权重越大，按实际占用频谱算重叠（宽信道压住
 * 一片信道，不只压主信道）。候选按 20MHz 算：路由器开多宽由它自己定，
 * 这里只挑主信道落点。2.4GHz 只在 1/6/11 里选（互不重叠）；5GHz 在
 * 常用非 DFS 信道里选，避开雷达信道，免得路由时不时自己跳走。
 * [ownBssid] 是自家 AP，必须排除：自家信号通常最强，不排除的话
 * 当前信道永远显得最挤，等于永远劝用户离开当前信道。
 */
fun recommendChannel(
    aps: List<ApInfo>,
    band: String,
    ownBssid: String = ""
): ChannelAdvice? {
    val candidates = when (band) {
        "2.4GHz" -> listOf(1, 6, 11)
        "5GHz" -> listOf(36, 40, 44, 48, 149, 153, 157, 161, 165)
        else -> return null
    }
    val neighbors = aps.filter {
        it.band == band &&
            (ownBssid.isBlank() || !it.bssid.equals(ownBssid, ignoreCase = true))
    }
    val scores = candidates.map { candidate ->
        val center = frequencyOfChannel(candidate, band)
        val score = neighbors.sumOf { ap ->
            val overlap = spectrumOverlap(center, 20, ap.centerMhz, ap.widthMhz)
            // -50dBm 的邻居约是 -80dBm 的 1000 倍功率，权重按功率算
            val power = 10.0.pow((ap.rssi + 90) / 10.0)
            overlap * power
        }
        candidate to score
    }.sortedBy { it.second }

    val best = scores.first()
    val bestCenter = frequencyOfChannel(best.first, band)
    val onBest = neighbors.count {
        spectrumOverlap(bestCenter, 20, it.centerMhz, it.widthMhz) > 0.0
    }
    val reason = when {
        neighbors.isEmpty() -> "无同频网络"
        onBest == 0 -> "最空"
        best.second <= 1.0 -> "最空"
        else -> "相对最空"
    }
    return ChannelAdvice(band, best.first, reason, scores)
}
