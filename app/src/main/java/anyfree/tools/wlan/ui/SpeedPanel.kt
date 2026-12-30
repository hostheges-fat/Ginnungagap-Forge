package anyfree.tools.wlan.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import anyfree.tools.wlan.LoadLatency
import anyfree.tools.wlan.SpeedPhase
import anyfree.tools.wlan.SpeedReading
import anyfree.tools.wlan.SpeedSnapshot
import anyfree.tools.wlan.SpeedTest
import java.util.Locale

@Composable
internal fun SpeedPanel(snapshot: SpeedSnapshot, initiallyExpanded: Boolean = false, onToggle: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 14.dp)) {
        val compact = maxWidth < with(LocalDensity.current) { 60.dp + 212.sp.toDp() }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SpeedColumn("下载", snapshot.download, SpeedTest::verdict, Modifier.weight(1f))
                SpeedColumn("上传", snapshot.upload, SpeedTest::uploadVerdict, Modifier.weight(1f))
                if (!compact) SpeedButton(snapshot.running, onToggle, Modifier.align(Alignment.CenterVertically))
            }
            if (compact) SpeedButton(snapshot.running, onToggle, Modifier.fillMaxWidth())
            when {
                snapshot.notice.isNotEmpty() -> SectionCaption(snapshot.notice)
                snapshot.idle != null -> LatencyReport(snapshot, snapshot.idle, initiallyExpanded)
                snapshot.running -> SectionCaption(if (snapshot.route.isBlank()) "正在检查网络…" else "${snapshot.route} · 正在测空闲延迟…")
            }
        }
    }
}

@Composable
private fun LatencyReport(snapshot: SpeedSnapshot, idle: LoadLatency, initiallyExpanded: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val download = snapshot.download
    val upload = snapshot.upload
    val peak = maxOf(1, idle.medianMs ?: 0, download.latency?.medianMs ?: 0, upload.latency?.medianMs ?: 0)
    val presses = remember { MutableInteractionSource() }
    HorizontalDivider(color = Line)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().bouncy(presses, 0.984f).clickable(presses, indication = null, role = Role.Button,
            onClickLabel = if (expanded) "收起采样明细" else "展开采样明细") { expanded = !expanded }
            .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("负载延迟", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
                modifier = Modifier.weight(1f))
            SectionCaption(snapshot.route)
            DisclosureArrow(expanded, Modifier.size(24.dp))
        }
        LatencyRow("空闲", idle, peak, null, null)
        LatencyRow("下载时", download.latency, peak, idle, download.phase)
        LatencyRow("上传时", upload.latency, peak, idle, upload.phase)
        AnimatedVisibility(expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HorizontalDivider(color = Line)
                SectionCaption("TCP 建连中位数 · 223.5.5.5:53")
                ProbeDetail("空闲", idle, null)
                ProbeDetail("下载", download.latency, download)
                ProbeDetail("上传", upload.latency, upload)
            }
        }
    }
}

@Composable
private fun LatencyRow(label: String, latency: LoadLatency?, peak: Int, idle: LoadLatency?, phase: SpeedPhase?) {
    val median = latency?.medianMs
    val delta = latency?.changeFrom(idle)
    val change = when {
        idle == null && median != null -> "基准"
        delta == null -> "—"
        delta > 0 -> "+$delta"
        delta == 0 -> "持平"
        else -> delta.toString()
    }
    val value = when {
        median != null -> "$median ms"
        phase == SpeedPhase.Running -> "采样中"
        phase == SpeedPhase.Stopped -> "已停止"
        latency == null -> "—"
        latency.attempts > 0 && latency.replies == 0 -> "无应答"
        else -> "样本不足"
    }
    val unit = with(LocalDensity.current) { 14.sp.toDp() }
    Row(Modifier.fillMaxWidth().clearAndSetSemantics {
        contentDescription = "$label，$value" + if (delta != null) "，相对空闲变化 $delta 毫秒" else ""
    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(label, Modifier.width(unit * 3.1f), color = Ink, fontSize = 14.sp)
        LinearProgressIndicator(progress = { (median ?: 0).toFloat() / peak },
            modifier = Modifier.weight(1f).height(5.dp), color = Primary, trackColor = Line, drawStopIndicator = {})
        Text(value, Modifier.width(unit * 4.3f), color = if (median == null) Muted else Ink,
            fontSize = 14.sp, textAlign = TextAlign.End)
        Text(change, Modifier.width(unit * 2.8f), color = if (delta == null) Muted else Primary,
            fontSize = 14.sp, textAlign = TextAlign.End, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ProbeDetail(label: String, latency: LoadLatency?, reading: SpeedReading?) {
    if (latency == null && reading?.bytes == 0L) return
    val samples = latency?.let { "有效 ${it.replies}/${it.attempts}" }
    val volume = reading?.let { String.format(Locale.CHINA, "%.1f MiB", it.bytes / 1048576.0) }
    AdaptivePair(leading = { SectionCaption(listOfNotNull(label, reading?.source, volume).joinToString(" · ")) },
        trailing = { samples?.let { SectionCaption(it) } })
}

@Composable
private fun SpeedButton(running: Boolean, onToggle: () -> Unit, modifier: Modifier) {
    val presses = remember { MutableInteractionSource() }
    Button(
        shape = CircleShape,
        interactionSource = presses,
        onClick = onToggle,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (running) Chip else Primary,
            contentColor = if (running) Primary else OnPrimary
        ),
        modifier = modifier.bouncy(presses, 0.94f).heightIn(min = 48.dp)
    ) {
        Text(if (running) "停止" else "测速", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun SpeedColumn(label: String, reading: SpeedReading, verdict: (Double) -> String, modifier: Modifier) {
    val speed = reading.mbps
    val detail = when (reading.phase) {
        SpeedPhase.Idle -> ""
        SpeedPhase.Running -> "测速中"
        SpeedPhase.Stopped -> "已停止"
        SpeedPhase.Finished -> speed?.let(verdict) ?: "测速源连不上"
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionCaption(if (speed == null) label else "$label Mbps")
        Text(
            speed?.let(SpeedTest::formatMbps) ?: "—",
            fontSize = 24.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold,
            color = if (speed == null) Faint else Ink
        )
        if (detail.isNotEmpty()) SectionCaption(detail)
    }
}
