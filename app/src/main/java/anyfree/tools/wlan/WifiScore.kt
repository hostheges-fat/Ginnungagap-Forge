package anyfree.tools.wlan

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 首页评分。纯函数，不碰安卓 API，公式和依据写在 PLAN.md「评分公式」。
 *
 * 原则：每项先按有依据的锚点换算成 0-100 分项分，再加权。
 * 没测到的项不算 0 分、也不编数：按剩余项的权重重新归一，
 * [WifiAssessment.measuredWeight] 记这次实际测了多少权重。
 * 频段本身不扣分（2.4GHz 干净时没毛病），只在诊断建议里出现，
 * 免得和干扰、协商速率重复扣。
 */
enum class ScorePart { SIGNAL, LATENCY, STABILITY, RATE, INTERFERENCE }

data class WifiAssessment(
    /** 没连 WiFi 或一项都没测到时为 null，界面显示「—」，不编分。 */
    val score: Int?,
    val diagnosis: String,
    val detail: String,
    val parts: Map<ScorePart, Double>,
    /** 本次参与评分的权重之和（满分 100），越低说明缺的数据越多。 */
    val measuredWeight: Int
)

/** 一轮延迟探针的结果。medianMs 为 null 表示全失败。 */
data class LatencyProbe(
    val medianMs: Int?,
    val jitterMs: Int?,
    val lossPercent: Int,
    val attempts: Int
)

object WifiScore {

    // 端到端实测（延迟+稳定=45）压过射频代理指标；
    // 信号与协商速率相关（MCS 由信噪比选），速率只给小权重防重复扣。
    private val WEIGHTS = mapOf(
        ScorePart.SIGNAL to 25,
        ScorePart.LATENCY to 25,
        ScorePart.STABILITY to 20,
        ScorePart.INTERFERENCE to 15,
        ScorePart.RATE to 15
    )

    fun assess(
        connected: Boolean,
        rssiDbm: Int?,
        linkSpeedMbps: Int?,
        band: String,
        latencyMs: Int?,
        jitterMs: Int?,
        lossPercent: Int?,
        interferenceDb: Double?
    ): WifiAssessment {
        if (!connected) {
            return WifiAssessment(null, "没连上 WiFi", "", emptyMap(), 0)
        }
        val parts = mutableMapOf<ScorePart, Double>()
        // 安卓拿不到信号时给 -127 这类哨兵值，超出合理范围一律当没测到
        if (rssiDbm != null && rssiDbm in -100..-20) {
            parts[ScorePart.SIGNAL] = signalScore(rssiDbm.toDouble())
        }
        if (latencyMs != null && latencyMs in 0..10_000) {
            parts[ScorePart.LATENCY] = latencyScore(latencyMs.toDouble())
        }
        stabilityScore(jitterMs, lossPercent)?.let { parts[ScorePart.STABILITY] = it }
        if (linkSpeedMbps != null && linkSpeedMbps in 1..10_000) {
            parts[ScorePart.RATE] = rateScore(linkSpeedMbps.toDouble())
        }
        if (interferenceDb != null && interferenceDb in -60.0..30.0) {
            parts[ScorePart.INTERFERENCE] = interferenceScore(interferenceDb)
        }
        if (parts.isEmpty()) {
            return WifiAssessment(null, "暂无数据", "还没测到网络质量", parts, 0)
        }
        val measuredWeight = parts.keys.sumOf { WEIGHTS.getValue(it) }
        val score = parts.entries.sumOf { (part, value) -> value * WEIGHTS.getValue(part) } /
            measuredWeight
        val (diagnosis, detail) = if (lossPercent == 100 && ScorePart.LATENCY !in parts) {
            "测试未连通" to "检查 WiFi 登录或宽带"
        } else diagnose(parts, band)
        return WifiAssessment(
            score.roundToInt().coerceIn(0, 100), diagnosis, detail, parts, measuredWeight
        )
    }

    /** 诊断只认最弱的一项，分数和话必须对得上。 */
    private fun diagnose(
        parts: Map<ScorePart, Double>,
        band: String
    ): Pair<String, String> {
        val (weakest, value) = parts.minByOrNull { it.value } ?: return "测不到" to ""
        if (value >= 75.0) {
            if (ScorePart.LATENCY !in parts) {
                val summary = if (ScorePart.SIGNAL in parts) "信号不错" else "仅供参考"
                return summary to "还没测到延迟"
            }
            return "状态很好" to ""
        }
        val signal = parts[ScorePart.SIGNAL]
        val weakSignal = signal != null && signal < 70.0
        return when (weakest) {
            ScorePart.SIGNAL ->
                (if (value < 50) "信号很弱" else "信号偏弱") to "靠近路由"
            ScorePart.LATENCY ->
                // 探针绑 WiFi 网且本 app 不进自己的隧道，延迟高
                // 只可能是信号或宽带，错怪节点只会让人白换
                (if (value < 50) "延迟很高" else "延迟偏高") to
                    if (weakSignal) "靠近路由" else "查宽带"
            ScorePart.STABILITY ->
                (if (value < 50) "连接不稳" else "有点不稳") to when {
                    weakSignal -> "靠近路由"
                    (parts[ScorePart.INTERFERENCE] ?: 100.0) < 60.0 ->
                        if (band == "2.4GHz") "切 5GHz" else "换信道"
                    else -> "稍后再测一次"
                }
            ScorePart.RATE ->
                (if (value < 50) "速率很低" else "速率偏低") to when {
                    // 信号弱时切 5GHz 只会更弱，先靠近路由；信号够强才谈频段
                    weakSignal -> "靠近路由"
                    band == "2.4GHz" -> "切 5GHz"
                    signal != null && signal < 75.0 -> "靠近路由"
                    else -> "先测下载速度"
                }
            ScorePart.INTERFERENCE ->
                (if (value < 50) "信道很挤" else "信道偏挤") to
                    if (band == "2.4GHz") "切 5GHz" else "换信道"
        }
    }

    /**
     * 信号：锚点对着业界设计线。-67 是语音/视频覆盖设计下限
     * （噪声底 -92 时 SNR 25dB），-70 是可靠数据下限，
     * -80 基本连通但不可靠，-90 贴噪声底。dB 本身是对数刻度，锚点间线性插值。
     */
    fun signalScore(rssiDbm: Double): Double = piecewise(
        rssiDbm,
        listOf(-90.0 to 0.0, -85.0 to 15.0, -80.0 to 30.0, -75.0 to 50.0,
            -70.0 to 70.0, -67.0 to 80.0, -60.0 to 92.0, -50.0 to 100.0)
    )

    /**
     * 延迟：探针到国内公共 DNS 的往返。单程 150ms 是交互透明线（ITU-T G.114），
     * 往返约 300ms 已明显拖；国内目标正常应在 50ms 内，游戏更敏感，锚点从严。
     */
    fun latencyScore(ms: Double): Double = piecewise(
        ms,
        listOf(10.0 to 100.0, 30.0 to 95.0, 50.0 to 85.0, 80.0 to 70.0,
            120.0 to 50.0, 200.0 to 30.0, 300.0 to 15.0, 500.0 to 0.0)
    )

    /**
     * 稳定：丢包权重高于抖动（抖动能被缓冲吸收，丢包要重传）。
     * 丢包锚点：3% 是语音可容忍上限量级（ITU-T G.1010，带丢包隐藏）；
     * 但探针只有 8 次、分辨率 12.5 个百分点，一次超时也可能是对端抖一下，
     * 所以不按真丢包率一刀切到 0。抖动锚点：30ms 是 VoIP 通行目标量级。
     * 两样都没测到返回 null；只测到一样就只用一样。
     */
    fun stabilityScore(jitterMs: Int?, lossPercent: Int?): Double? {
        val jitter = jitterMs?.takeIf { it in 0..10_000 }?.let {
            piecewise(
                it.toDouble(),
                listOf(0.0 to 100.0, 5.0 to 95.0, 10.0 to 85.0, 20.0 to 70.0,
                    30.0 to 50.0, 50.0 to 30.0, 80.0 to 10.0, 120.0 to 0.0)
            )
        }
        val loss = lossPercent?.takeIf { it in 0..100 }?.let {
            piecewise(
                it.toDouble(),
                listOf(0.0 to 100.0, 10.0 to 75.0, 20.0 to 50.0, 40.0 to 25.0, 100.0 to 0.0)
            )
        }
        return when {
            jitter != null && loss != null -> 0.4 * jitter + 0.6 * loss
            else -> jitter ?: loss
        }
    }

    /**
     * 协商速率是 PHY 理论上限，实际吞吐约一半上下（半双工+开销）。
     * 锚点按够不够用定：72 约剩 36Mbps，一路 4K 勉强；150 约剩 75，多路够；
     * 433 以上对家庭宽带不再是瓶颈。锚点间按 log2 插值（速率是倍数关系）。
     */
    fun rateScore(mbps: Double): Double {
        if (mbps <= 0) return 0.0
        val anchors = listOf(6.0 to 10.0, 24.0 to 45.0, 72.0 to 70.0, 150.0 to 85.0, 433.0 to 100.0)
        val x = log2(mbps)
        return piecewise(x, anchors.map { (rate, score) -> log2(rate) to score })
    }

    /**
     * 信道干扰：邻居重叠功率与自家信号的比值（dB），越接近 0 越挤。
     * -20dB 以下邻居功率不到自家 1%，可忽略；0dB 同信道同强度，
     * 要和对方抢一半空口。注意这只是信标功率，不是对方的实际占用率。
     */
    fun interferenceScore(interferenceDb: Double): Double = piecewise(
        interferenceDb,
        listOf(-25.0 to 100.0, -20.0 to 95.0, -15.0 to 85.0, -10.0 to 70.0,
            -5.0 to 50.0, 0.0 to 30.0, 5.0 to 15.0, 10.0 to 0.0)
    )

    data class Neighbor(
        val rssiDbm: Int,
        val channel: Int,
        /** 实际中心频率 MHz；0 表示未知，按信道号推。 */
        val centerFrequencyMhz: Int = 0,
        /** 实际占用带宽 MHz；未知按 20。 */
        val widthMhz: Int = 20
    )

    /**
     * 干扰比（dB）= 10*log10( Σ 重叠系数 * 10^((邻居RSSI-自家RSSI)/10) )。
     * 功率按线性相加，不能拿 dBm 直接加。重叠系数按实际占用频谱算
     * （见 spectrumOverlap）：邻居开 80MHz 时压住一片信道，只按主信道
     * 算会把被压住的信道当成没干扰。自家带宽/中心同样取扫描结果，
     * 拿不到时按 20MHz 主信道算。
     * [neighbors] 为 null 表示没扫描数据（无权限/缓存过期），返回 null 不编；
     * 空表表示扫过且没邻居，返回 -40（地板值，分项满分）。
     */
    fun interferenceDb(
        ownRssiDbm: Int,
        ownChannel: Int,
        band: String,
        neighbors: List<Neighbor>?,
        ownCenterFrequencyMhz: Int = 0,
        ownWidthMhz: Int = 20
    ): Double? {
        if (neighbors == null) return null
        if (ownRssiDbm !in -100..-20 || ownChannel <= 0) return null
        val ownCenter = if (ownCenterFrequencyMhz > 0) ownCenterFrequencyMhz
            else frequencyOfChannel(ownChannel, band)
        if (ownCenter <= 0) return null
        var ratio = 0.0
        for (neighbor in neighbors) {
            if (neighbor.rssiDbm !in -100..-20 || neighbor.channel <= 0) continue
            val neighborCenter = if (neighbor.centerFrequencyMhz > 0) {
                neighbor.centerFrequencyMhz
            } else {
                frequencyOfChannel(neighbor.channel, band)
            }
            val overlap = spectrumOverlap(
                ownCenter, ownWidthMhz, neighborCenter, neighbor.widthMhz
            )
            if (overlap <= 0.0) continue
            ratio += overlap * 10.0.pow((neighbor.rssiDbm - ownRssiDbm) / 10.0)
        }
        if (ratio <= 0.0) return -40.0
        return (10.0 * log10(ratio)).coerceAtLeast(-40.0)
    }

    /**
     * 一轮探针样本算中位延迟/抖动/失败率。纯函数。
     * 延迟取中位数抗单次尖峰；抖动只算相邻两次都成功的差，
     * 失败样本不参与、也不把不相邻的样本硬凑成一对。
     */
    fun probeStats(samples: List<Int?>): LatencyProbe {
        if (samples.isEmpty()) return LatencyProbe(null, null, 100, 0)
        val ok = samples.filterNotNull().sorted()
        val loss = ((samples.size - ok.size) * 100f / samples.size).roundToInt()
        if (ok.isEmpty()) return LatencyProbe(null, null, loss, samples.size)
        val median = if (ok.size % 2 == 1) ok[ok.size / 2]
            else (ok[ok.size / 2 - 1] + ok[ok.size / 2]) / 2
        val diffs = samples.zipWithNext { a, b ->
            if (a != null && b != null) abs(a - b) else null
        }.filterNotNull()
        val jitter = if (diffs.isEmpty()) null else diffs.average().roundToInt()
        return LatencyProbe(median, jitter, loss, samples.size)
    }

    /** 锚点分段线性，锚点外取端点值。锚点必须按 x 升序。 */
    private fun piecewise(x: Double, anchors: List<Pair<Double, Double>>): Double {
        if (x <= anchors.first().first) return anchors.first().second
        if (x >= anchors.last().first) return anchors.last().second
        for (i in 1 until anchors.size) {
            val (x1, y1) = anchors[i]
            if (x <= x1) {
                val (x0, y0) = anchors[i - 1]
                return y0 + (y1 - y0) * (x - x0) / (x1 - x0)
            }
        }
        return anchors.last().second
    }

    private fun log2(x: Double): Double = kotlin.math.ln(x) / kotlin.math.ln(2.0)
}
