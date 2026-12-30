package anyfree.tools.wlan.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import anyfree.tools.wlan.ScorePart
import anyfree.tools.wlan.WifiAssessment
import kotlin.math.roundToInt

@Composable
internal fun ScoreBlock(assessment: WifiAssessment, initiallyExpanded: Boolean = false) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val score = assessment.score
    val presses = remember { MutableInteractionSource() }
    val fraction = animateFloatAsState((score ?: 0) / 100f, ValueMotion, label = "scoreRing")
    Column {
        Row(Modifier.fillMaxWidth().bouncy(presses, 0.984f).clickable(presses, indication = null,
            enabled = score != null, role = Role.Button,
            onClickLabel = if (expanded) "收起评分明细" else "展开评分明细") { expanded = !expanded }
            .padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            val ring = Primary
            val track = Line
            val scale = LocalDensity.current.fontScale
            Box(Modifier.size(if (scale > 1.15f) 96.dp else 112.dp).clearAndSetSemantics {
                contentDescription = if (score == null) "暂无评分" else "Wi-Fi 评分 $score 分，满分 100 分"
            }, contentAlignment = Alignment.Center) {
                Canvas(Modifier.matchParentSize().padding(3.dp)) {
                    val stroke = Stroke(4.dp.toPx(), cap = StrokeCap.Round)
                    drawCircle(track, style = stroke)
                    if (score != null && score > 0) drawArc(ring, -90f, fraction.value * 360f, false, style = stroke)
                }
                Text(score?.toString() ?: "—", color = if (score == null) Muted else Ink,
                    fontSize = (38f / scale.coerceAtLeast(1f)).sp, fontWeight = FontWeight.SemiBold)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                SectionCaption("Wi-Fi 评分  ·  ${assessment.parts.size}/${ScorePart.entries.size} 项")
                Text(assessment.diagnosis, color = Ink, fontSize = 21.sp,
                    lineHeight = 27.sp, fontWeight = FontWeight.SemiBold)
                if (assessment.detail.isNotBlank()) SectionCaption(assessment.detail)
            }
            if (score != null) DisclosureArrow(expanded, Modifier.size(22.dp))
        }
        AnimatedVisibility(expanded && score != null) {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                HorizontalDivider(color = Line)
                ScorePart.entries.forEach { part -> ScorePartRow(part, assessment.parts[part]) }
                SectionCaption("已测项占总权重 ${assessment.measuredWeight}%")
            }
        }
    }
}

@Composable
private fun ScorePartRow(part: ScorePart, score: Double?) {
    val label = when (part) {
        ScorePart.SIGNAL -> "信号"
        ScorePart.LATENCY -> "延迟"
        ScorePart.STABILITY -> "稳定"
        ScorePart.RATE -> "速率"
        ScorePart.INTERFERENCE -> "干扰"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, color = Ink, fontSize = 14.sp)
        LinearProgressIndicator(progress = { ((score ?: 0.0) / 100.0).toFloat() },
            modifier = Modifier.weight(1f).height(4.dp), color = Primary, trackColor = Line, drawStopIndicator = {})
        Text(score?.let { "${it.roundToInt()} 分" } ?: "未测", color = Ink, fontSize = 14.sp,
            textAlign = TextAlign.End, modifier = Modifier.widthIn(min = with(LocalDensity.current) { 14.sp.toDp() * 3.4f }))
    }
}
