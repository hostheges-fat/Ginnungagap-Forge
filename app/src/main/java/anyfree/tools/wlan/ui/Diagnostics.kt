package anyfree.tools.wlan.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import anyfree.tools.wlan.ScoreHistory
import anyfree.tools.wlan.WifiState

@Composable
internal fun ScoreCurve(points: List<ScoreHistory.Point>) {
    val ink = Primary
    val marker = Orange
    val now = points.last().timeMs
    val start = now - 24 * 60 * 60 * 1000L
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(72.dp)
    ) {
        val coords = points.map { point ->
            val x = ((point.timeMs - start).toFloat() / (now - start).coerceAtLeast(1)) * size.width
            val y = size.height - (point.score / 100f) * size.height
            Offset(x.coerceIn(0f, size.width), y.coerceIn(4f, size.height - 4f))
        }
        for (i in 1 until coords.size) {
            drawLine(ink, coords[i - 1], coords[i], strokeWidth = 3f, cap = StrokeCap.Round)
        }
        coords.lastOrNull()?.let { drawCircle(marker, radius = 4.dp.toPx(), center = it) }
    }
}

@Composable
internal fun DataGrid(wifi: WifiState, latencyMs: Int?) {
    MetricGrid(
        items = listOf(
            MetricItem(NetworkSymbol.Pulse, "延迟", latencyMs?.toString() ?: "—", "ms"),
            MetricItem(
                NetworkSymbol.Rate, "协商速率",
                if (wifi.connected && wifi.linkSpeedMbps > 0) wifi.linkSpeedMbps.toString() else "—",
                "Mbps"
            ),
            MetricItem(NetworkSymbol.Signal, "信号", if (wifi.connected && wifi.rssi in -100..-20) wifi.rssi.toString() else "—", "dBm"),
            MetricItem(
                NetworkSymbol.Channel, "信道",
                if (wifi.connected && wifi.channel > 0) wifi.channel.toString() else "—",
                wifi.band
            )
        )
    )
}
