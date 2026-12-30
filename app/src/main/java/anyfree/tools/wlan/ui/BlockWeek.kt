package anyfree.tools.wlan.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import anyfree.tools.wlan.BlockStats
import anyfree.tools.wlan.BlockStatsState
import anyfree.tools.wlan.UserRule
import anyfree.tools.wlan.UserRuleAction
import anyfree.tools.wlan.blockDayKeys
import anyfree.tools.wlan.countOn
import kotlinx.coroutines.delay
import java.time.ZonedDateTime

@Composable
internal fun RuleScope(host: String, rule: UserRule?) {
    Column(Modifier.padding(top = 3.dp, bottom = 12.dp)) {
        Text("$host 及其子域名", fontSize = 14.sp, lineHeight = 20.sp, color = Primary, fontWeight = FontWeight.Medium)
        val current = if (rule?.action == UserRuleAction.ALLOW) "放行" else "拦截"
        SectionCaption(when {
            rule == null -> "个人规则优先于内置拦截。"
            rule.host == host -> "已设为$current，更改会替换原规则。"
            else -> "当前随 ${rule.host} $current，单独设置后优先。"
        })
    }
}

@Composable
internal fun blockToday(active: Boolean): String {
    val started = rememberStarted()
    val resume = rememberResumeTick()
    var day by remember { mutableStateOf(BlockStats.todayKey()) }
    LaunchedEffect(active, started, resume) {
        if (!active || !started) return@LaunchedEffect
        while (true) {
            val now = ZonedDateTime.now()
            val next = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
            day = BlockStats.todayKey()
            delay((next.toInstant().toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(100L))
        }
    }
    return day
}

@Composable
internal fun BlockWeek(active: Boolean) {
    val current by BlockStats.state.collectAsStateWhenActive(active)
    val day = blockToday(active)
    if (current.total > 0L) {
        HorizontalDivider(color = Line)
        WeekChart(current, day)
    }
}

@Composable
internal fun WeekChart(stats: BlockStatsState, day: String, initialSelection: String = day) {
    val days = remember(day) { blockDayKeys(day) }
    var selection by rememberSaveable(day) { mutableStateOf(initialSelection) }
    val selected = selection.takeIf { it in days } ?: day
    val peak = days.maxOf { stats.countOn(it) ?: 0L }.coerceAtLeast(1L)
    fun title(key: String) = if (key == day) "今天" else "${key.substring(4, 6)}/${key.takeLast(2)}"
    fun label(key: String) = stats.countOn(key)?.let { "$it 条" } ?: if (key == day) "0 条" else "无记录"
    Column(Modifier.padding(vertical = 16.dp)) {
        AdaptivePair(leading = {
            Text("近七日拦截", fontSize = 16.sp, color = Ink, fontWeight = FontWeight.SemiBold)
        }, trailing = {
            AnimatedContent(selected, transitionSpec = { contentMotion() }, label = "blockDay") { key ->
                Text("${title(key)} · ${label(key)}", color = Primary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        })
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            days.forEach { key ->
                val presses = remember { MutableInteractionSource() }
                val chosen = key == selected
                val amount = stats.countOn(key)
                val fraction = animateFloatAsState((amount ?: 0L).toFloat() / peak, ValueMotion, label = "blockHeight")
                val color = animateColorAsState(if (chosen) Primary else Track, InkMotion, label = "blockBar")
                val track = Line
                val point = if (chosen) Primary else Faint
                Column(Modifier.weight(1f).bouncy(presses, 0.945f)
                    .semantics { contentDescription = "${title(key)}，${label(key)}" }
                    .selectable(chosen, interactionSource = presses, indication = null, role = Role.RadioButton) { selection = key }
                    .padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Canvas(Modifier.fillMaxWidth().height(68.dp)) {
                        val thickness = minOf(14.dp.toPx(), size.width * 0.45f)
                        val foot = Offset(center.x, size.height - thickness / 2f)
                        val length = size.height - thickness
                        drawLine(track, foot, foot.copy(y = foot.y - length), thickness, StrokeCap.Round)
                        if (amount != null && amount > 0L) {
                            drawLine(color.value, foot, foot.copy(y = foot.y - length * fraction.value), thickness, StrokeCap.Round)
                        } else drawLine(point, foot.copy(x = center.x - 2.dp.toPx()), foot.copy(x = center.x + 2.dp.toPx()),
                            1.5.dp.toPx(), StrokeCap.Round)
                    }
                    Spacer(Modifier.height(7.dp))
                    Text(if (key == day) "今" else key.takeLast(2), fontSize = 13.sp,
                        color = if (chosen) Primary else Muted, fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        SectionCaption("仅统计可计数的拦截。短横线表示无记录。")
    }
}
